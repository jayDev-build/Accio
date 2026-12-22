package com.accio.delivery.service;

import com.accio.delivery.common.ApiException;
import com.accio.delivery.domain.Restaurant;
import com.accio.delivery.domain.Rider;
import com.accio.delivery.domain.User;
import com.accio.delivery.dto.AuthDtos.*;
import com.accio.delivery.repository.RestaurantRepository;
import com.accio.delivery.repository.RiderRepository;
import com.accio.delivery.repository.UserRepository;
import com.accio.delivery.security.AuthPrincipal;
import com.accio.delivery.security.JwtService;
import com.accio.delivery.security.Role;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(
            UserRepository userRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService
    ) {
        this.userRepository = userRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        String email = request.email().trim().toLowerCase();
        if (userRepository.existsByEmail(email)) {
            throw ApiException.conflict("EMAIL_EXISTS", "An account with this email already exists");
        }
        String prefix = switch (request.role()) {
            case CUSTOMER -> "cust_";
            case RESTAURANT -> "rest_";
            case RIDER -> "rider_";
            case ADMIN -> "adm_";
        };
        String id = prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        User user = new User(id, email, passwordEncoder.encode(request.password()), request.fullName(), request.role());
        userRepository.save(user);

        String restaurantId = null;
        String riderId = null;
        if (request.role() == Role.RESTAURANT) {
            double lat = request.lat() != null ? request.lat() : 28.6139;
            double lng = request.lng() != null ? request.lng() : 77.2090;
            String restName = request.restaurantName() != null ? request.restaurantName() : request.fullName();
            Restaurant r = new Restaurant(id, id, restName, lat, lng, request.address());
            restaurantRepository.save(r);
            restaurantId = r.getId();
        } else if (request.role() == Role.RIDER) {
            int cap = request.riderCapacity() != null && request.riderCapacity() > 0 ? request.riderCapacity() : 2;
            Rider rider = new Rider(id, id, cap);
            riderRepository.save(rider);
            riderId = rider.getId();
        }

        String token = jwtService.generateToken(user.getId(), user.getEmail(), user.getRole());
        return new AuthResponse(user.getId(), user.getEmail(), user.getFullName(), user.getRole(), token, restaurantId, riderId);
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        String email = request.email().trim().toLowerCase();
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password"));
        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }
        String restaurantId = user.getRole() == Role.RESTAURANT
                ? restaurantRepository.findByOwnerUserId(user.getId()).stream().findFirst().map(Restaurant::getId).orElse(null)
                : null;
        String riderId = user.getRole() == Role.RIDER
                ? riderRepository.findByUserId(user.getId()).map(Rider::getId).orElse(null)
                : null;
        String token = jwtService.generateToken(user.getId(), user.getEmail(), user.getRole());
        return new AuthResponse(user.getId(), user.getEmail(), user.getFullName(), user.getRole(), token, restaurantId, riderId);
    }

    @Transactional(readOnly = true)
    public MeResponse me(AuthPrincipal principal) {
        User user = userRepository.findById(principal.id())
                .orElseThrow(() -> ApiException.notFound("USER_NOT_FOUND", "User not found"));
        String restaurantId = user.getRole() == Role.RESTAURANT
                ? restaurantRepository.findByOwnerUserId(user.getId()).stream().findFirst().map(Restaurant::getId).orElse(null)
                : null;
        String riderId = user.getRole() == Role.RIDER
                ? riderRepository.findByUserId(user.getId()).map(Rider::getId).orElse(null)
                : null;
        return new MeResponse(user.getId(), user.getEmail(), user.getFullName(), user.getRole(), restaurantId, riderId);
    }
}
