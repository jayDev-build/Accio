package com.accio.delivery.service;

import com.accio.delivery.common.ApiException;
import com.accio.delivery.config.AppProperties;
import com.accio.delivery.domain.Restaurant;
import com.accio.delivery.domain.Rider;
import com.accio.delivery.domain.User;
import com.accio.delivery.dto.EvalDtos.*;
import com.accio.delivery.repository.RestaurantRepository;
import com.accio.delivery.repository.RiderRepository;
import com.accio.delivery.repository.UserRepository;
import com.accio.delivery.security.JwtService;
import com.accio.delivery.security.Role;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class EvalService {

    private final UserRepository userRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final RiderLocationStore locationStore;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AppProperties properties;

    public EvalService(
            UserRepository userRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            RiderLocationStore locationStore,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            AppProperties properties
    ) {
        this.userRepository = userRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.locationStore = locationStore;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.properties = properties;
    }

    @Transactional
    public ActorsResponse createActors(ActorsRequest request) {
        if (!properties.eval().enabled()) {
            throw ApiException.notFound("EVAL_DISABLED", "Evaluation hooks are disabled");
        }

        double baseLat = request.near() != null ? request.near().lat() : 28.6139;
        double baseLng = request.near() != null ? request.near().lng() : 77.2090;
        int capacity = request.riderCapacity() != null ? request.riderCapacity() : 2;
        String dummyPasswordHash = passwordEncoder.encode(UUID.randomUUID().toString());
        String batch = UUID.randomUUID().toString().replace("-", "").substring(0, 8);

        List<RiderActor> riders = new ArrayList<>();
        for (int i = 0; i < request.riders(); i++) {
            String id = "rider_" + batch + "_" + i;
            String email = id + "@eval.local";
            userRepository.save(new User(id, email, dummyPasswordHash, "Eval Rider " + i, Role.RIDER));
            Rider rider = new Rider(id, id, capacity);
            if (properties.eval().seedRidersOnline()) {
                Instant now = Instant.now();
                double lat = baseLat + (i * 0.0005);
                double lng = baseLng + (i * 0.0005);
                rider.recordPing(lat, lng, now);
                locationStore.updateLocation(id, lat, lng, now);
            }
            riderRepository.save(rider);
            String token = jwtService.generateToken(id, email, Role.RIDER);
            riders.add(new RiderActor(id, token, capacity));
        }

        List<BasicActor> restaurants = new ArrayList<>();
        for (int i = 0; i < request.restaurants(); i++) {
            String id = "rest_" + batch + "_" + i;
            String email = id + "@eval.local";
            userRepository.save(new User(id, email, dummyPasswordHash, "Eval Restaurant " + i, Role.RESTAURANT));
            restaurantRepository.save(new Restaurant(
                    id, id, "Eval Kitchen " + i,
                    baseLat + (i * 0.0003), baseLng + (i * 0.0003),
                    "Eval Address " + i
            ));
            String token = jwtService.generateToken(id, email, Role.RESTAURANT);
            restaurants.add(new BasicActor(id, token));
        }

        List<BasicActor> customers = new ArrayList<>();
        for (int i = 0; i < request.customers(); i++) {
            String id = "cust_" + batch + "_" + i;
            String email = id + "@eval.local";
            userRepository.save(new User(id, email, dummyPasswordHash, "Eval Customer " + i, Role.CUSTOMER));
            String token = jwtService.generateToken(id, email, Role.CUSTOMER);
            customers.add(new BasicActor(id, token));
        }

        return new ActorsResponse(riders, restaurants, customers);
    }
}
