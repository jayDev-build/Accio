package com.accio.delivery.dto;

import com.accio.delivery.security.Role;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class AuthDtos {

    private AuthDtos() {}

    public record RegisterRequest(
            @NotBlank @Email String email,
            @NotBlank @Size(min = 6, max = 128) String password,
            @NotBlank @Size(max = 255) String fullName,
            @NotNull Role role,
            String restaurantName,
            Double lat,
            Double lng,
            String address,
            Integer riderCapacity
    ) {}

    public record LoginRequest(
            @NotBlank @Email String email,
            @NotBlank String password
    ) {}

    public record AuthResponse(
            String id,
            String email,
            String fullName,
            Role role,
            String token,
            String restaurantId,
            String riderId
    ) {}

    public record MeResponse(
            String id,
            String email,
            String fullName,
            Role role,
            String restaurantId,
            String riderId
    ) {}
}
