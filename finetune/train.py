"""QLoRA fine-tuning of a small instruct model into the payment explainer.

Plain PyTorch + PEFT (no trainer framework), so it keeps working as libraries change:
  * base model loaded in 4-bit NF4 (bitsandbytes) on a GPU  -> QLoRA
  * LoRA adapters (r=16) on every attention and MLP projection; only they are trained
  * loss only on the assistant's answer (prompt tokens are masked with -100)
  * evaluation on held-out payments with finetune/scoring.py, before and after training

Colab (free T4 GPU), about 10 minutes:
    python finetune/train.py --model Qwen/Qwen2.5-0.5B-Instruct --epochs 2 --out runs/explainer
CPU smoke test (tiny random model, a few steps, checks the pipeline end to end):
    python finetune/train.py --model trl-internal-testing/tiny-Qwen2ForCausalLM-2.5 --no-4bit \
        --max-steps 4 --eval-limit 4 --out runs/smoke
"""
from __future__ import annotations

import argparse
import json
import math
import random
import sys
import time
from pathlib import Path

import torch
from peft import LoraConfig, PeftModel, get_peft_model, prepare_model_for_kbit_training
from transformers import AutoModelForCausalLM, AutoTokenizer, get_cosine_schedule_with_warmup

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from scoring import score, summarize  # noqa: E402

TARGETS = ["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"]


def load_rows(path: Path, limit: int | None = None) -> list[dict]:
    rows = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    return rows[:limit] if limit else rows


def encode(tok, row: dict, max_len: int) -> dict:
    """input_ids for prompt+answer; labels = -100 on the prompt so only the answer is learned."""
    prompt = tok.apply_chat_template(row["messages"][:-1], tokenize=False, add_generation_prompt=True)
    full = prompt + row["messages"][-1]["content"] + tok.eos_token
    p_ids = tok(prompt, add_special_tokens=False)["input_ids"]
    ids = tok(full, add_special_tokens=False)["input_ids"][:max_len]
    labels = [-100] * min(len(p_ids), len(ids)) + ids[len(p_ids):]
    return {"input_ids": ids, "labels": labels[:len(ids)]}


def batches(examples: list[dict], size: int, pad_id: int, shuffle: bool, rng: random.Random):
    order = list(range(len(examples)))
    if shuffle:
        rng.shuffle(order)
    for i in range(0, len(order), size):
        chunk = [examples[j] for j in order[i:i + size]]
        width = max(len(e["input_ids"]) for e in chunk)
        ids = torch.full((len(chunk), width), pad_id)
        labels = torch.full((len(chunk), width), -100)
        mask = torch.zeros((len(chunk), width), dtype=torch.long)
        for k, e in enumerate(chunk):
            n = len(e["input_ids"])
            ids[k, :n] = torch.tensor(e["input_ids"])
            labels[k, :n] = torch.tensor(e["labels"])
            mask[k, :n] = 1
        yield {"input_ids": ids, "labels": labels, "attention_mask": mask}


@torch.no_grad()
def generate_all(model, tok, rows: list[dict], device, max_new_tokens: int = 120) -> list[str]:
    model.eval()
    tok.padding_side = "left"
    outs = []
    for i in range(0, len(rows), 8):
        prompts = [tok.apply_chat_template(r["messages"][:-1], tokenize=False, add_generation_prompt=True)
                   for r in rows[i:i + 8]]
        enc = tok(prompts, return_tensors="pt", padding=True, add_special_tokens=False).to(device)
        gen = model.generate(**enc, max_new_tokens=max_new_tokens, do_sample=False,
                             pad_token_id=tok.pad_token_id)
        outs += tok.batch_decode(gen[:, enc["input_ids"].shape[1]:], skip_special_tokens=True)
    tok.padding_side = "right"
    return [o.strip() for o in outs]


def evaluate(model, tok, rows, device, label: str) -> dict:
    t0 = time.time()
    answers = generate_all(model, tok, rows, device)
    results = [score(a, r["tx"]) | {"answer": a, "expected": r["messages"][-1]["content"]}
               for a, r in zip(answers, rows)]
    summary = summarize(results) | {"model": label, "seconds": round(time.time() - t0, 1)}
    print(f"[eval] {label}: {json.dumps(summary)}")
    for r in results[:3]:
        print(f"   - {r['answer'][:160]!r}")
    return {"summary": summary, "results": results}


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Qwen/Qwen2.5-0.5B-Instruct")
    ap.add_argument("--data", default=str(HERE / "data"))
    ap.add_argument("--out", default="runs/explainer")
    ap.add_argument("--epochs", type=float, default=2.0)
    ap.add_argument("--max-steps", type=int, default=0, help="stop early (smoke tests)")
    ap.add_argument("--batch", type=int, default=8)
    ap.add_argument("--lr", type=float, default=2e-4)
    ap.add_argument("--rank", type=int, default=16)
    ap.add_argument("--max-len", type=int, default=384)
    ap.add_argument("--eval-limit", type=int, default=120)
    ap.add_argument("--no-4bit", action="store_true", help="plain LoRA (CPU, or no bitsandbytes)")
    ap.add_argument("--seed", type=int, default=7)
    args = ap.parse_args()

    torch.manual_seed(args.seed)
    rng = random.Random(args.seed)
    device = "cuda" if torch.cuda.is_available() else "cpu"
    use_4bit = device == "cuda" and not args.no_4bit
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    print(f"device={device} 4bit={use_4bit} model={args.model}")

    tok = AutoTokenizer.from_pretrained(args.model)
    if tok.pad_token is None:
        tok.pad_token = tok.eos_token
    tok.padding_side = "right"

    load_kw: dict = {}
    if use_4bit:
        from transformers import BitsAndBytesConfig
        load_kw["quantization_config"] = BitsAndBytesConfig(
            load_in_4bit=True, bnb_4bit_quant_type="nf4", bnb_4bit_use_double_quant=True,
            bnb_4bit_compute_dtype=torch.float16)
        load_kw["device_map"] = {"": 0}
    else:
        load_kw["dtype"] = torch.float32
    model = AutoModelForCausalLM.from_pretrained(args.model, **load_kw)
    if not use_4bit:
        model.to(device)

    train_rows = load_rows(Path(args.data) / "train.jsonl")
    eval_rows = load_rows(Path(args.data) / "eval.jsonl", args.eval_limit)
    report = {"base": evaluate(model, tok, eval_rows, device, "base")}

    if use_4bit:
        model = prepare_model_for_kbit_training(model, use_gradient_checkpointing=True)
    present = {n.split(".")[-1] for n, _ in model.named_modules()}
    lora = LoraConfig(r=args.rank, lora_alpha=args.rank * 2, lora_dropout=0.05, bias="none",
                      task_type="CAUSAL_LM", target_modules=[t for t in TARGETS if t in present])
    model = get_peft_model(model, lora)
    model.print_trainable_parameters()

    examples = [encode(tok, r, args.max_len) for r in train_rows]
    steps_per_epoch = math.ceil(len(examples) / args.batch)
    total = args.max_steps or int(steps_per_epoch * args.epochs)
    opt = torch.optim.AdamW([p for p in model.parameters() if p.requires_grad], lr=args.lr, weight_decay=0.0)
    sched = get_cosine_schedule_with_warmup(opt, max(1, total // 20), total)
    scaler = torch.amp.GradScaler("cuda", enabled=device == "cuda")

    model.train()
    step, t0, losses = 0, time.time(), []
    while step < total:
        for batch in batches(examples, args.batch, tok.pad_token_id, True, rng):
            batch = {k: v.to(device) for k, v in batch.items()}
            with torch.autocast(device_type="cuda", dtype=torch.float16, enabled=device == "cuda"):
                loss = model(**batch).loss
            scaler.scale(loss).backward()
            scaler.unscale_(opt)
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            scaler.step(opt)
            scaler.update()
            opt.zero_grad(set_to_none=True)
            sched.step()
            step += 1
            losses.append(loss.item())
            if step % 10 == 0 or step == total:
                print(f"step {step}/{total} loss {sum(losses[-10:]) / len(losses[-10:]):.4f} "
                      f"({time.time() - t0:.0f}s)")
            if step >= total:
                break

    report["fine_tuned"] = evaluate(model, tok, eval_rows, device, "fine-tuned")
    report["training"] = {"steps": step, "final_loss": round(sum(losses[-10:]) / len(losses[-10:]), 4),
                          "seconds": round(time.time() - t0, 1), "examples": len(examples),
                          "lora_rank": args.rank, "qlora_4bit": use_4bit, "base_model": args.model}
    model.save_pretrained(out / "adapter")
    tok.save_pretrained(out / "adapter")
    (out / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")

    # Merge the adapter into a full-precision copy of the base model, for GGUF export / Ollama.
    del model
    if device == "cuda":
        torch.cuda.empty_cache()
    base = AutoModelForCausalLM.from_pretrained(args.model, dtype=torch.float16 if device == "cuda" else torch.float32)
    merged = PeftModel.from_pretrained(base, out / "adapter").merge_and_unload()
    merged.save_pretrained(out / "merged", safe_serialization=True)
    tok.save_pretrained(out / "merged")
    b, f = report["base"]["summary"]["mean_score"], report["fine_tuned"]["summary"]["mean_score"]
    print(f"\nDONE. score base {b:.3f} -> fine-tuned {f:.3f}. Adapter: {out / 'adapter'}, merged: {out / 'merged'}")


if __name__ == "__main__":
    main()
