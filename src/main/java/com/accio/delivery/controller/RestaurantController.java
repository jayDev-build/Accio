package com.accio.delivery.controller;

import com.accio.delivery.common.ApiException;
import com.accio.delivery.dto.OrderDtos.RestaurantResponse;
import com.accio.delivery.repository.RestaurantRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/restaurants")
@Tag(name = "Restaurants", description = "Browse active restaurants")
public class RestaurantController {

    private final RestaurantRepository restaurantRepository;

    public RestaurantController(RestaurantRepository restaurantRepository) {
        this.restaurantRepository = restaurantRepository;
    }

    @GetMapping
    @Operation(summary = "List active restaurants")
    public ResponseEntity<List<RestaurantResponse>> listRestaurants() {
        List<RestaurantResponse> list = restaurantRepository.findByActiveTrue().stream()
                .map(r -> new RestaurantResponse(r.getId(), r.getName(), r.getLat(), r.getLng(), r.getAddress(), r.isActive()))
                .toList();
        return ResponseEntity.ok(list);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get restaurant details")
    public ResponseEntity<RestaurantResponse> getRestaurant(@PathVariable String id) {
        return restaurantRepository.findById(id)
                .map(r -> ResponseEntity.ok(new RestaurantResponse(
                        r.getId(), r.getName(), r.getLat(), r.getLng(), r.getAddress(), r.isActive())))
                .orElseThrow(() -> ApiException.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found"));
    }
}
