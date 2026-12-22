package com.accio.delivery.repository;

import com.accio.delivery.domain.Restaurant;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface RestaurantRepository extends JpaRepository<Restaurant, String> {
    List<Restaurant> findByOwnerUserId(String ownerUserId);
    List<Restaurant> findByActiveTrue();
}
