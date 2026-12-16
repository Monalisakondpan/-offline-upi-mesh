package com.demo.upimesh.model;

import jakarta.persistence.*;

import java.time.Instant;

/** A login for the API. See V7__create_app_users.sql. */
@Entity
@Table(name = "app_users")
public class AppUser {

    public enum Role { USER, ADMIN }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 50)
    private String username;

    @Column(nullable = false, length = 100)
    private String passwordHash; // BCrypt

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Role role;

    @Column(length = 100)
    private String vpa; // the one account a USER may act for; null for ADMIN

    @Column(nullable = false)
    private boolean enabled;

    @Column(nullable = false)
    private Instant createdAt;

    protected AppUser() {} // for JPA

    public Long getId() { return id; }
    public String getUsername() { return username; }
    public String getPasswordHash() { return passwordHash; }
    public Role getRole() { return role; }
    public String getVpa() { return vpa; }
    public boolean isEnabled() { return enabled; }
    public Instant getCreatedAt() { return createdAt; }
}
