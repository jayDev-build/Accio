package com.accio.delivery.security;

public record AuthPrincipal(
        String id,
        String email,
        Role role
) {}
