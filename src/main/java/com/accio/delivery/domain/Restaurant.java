package com.accio.delivery.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "restaurants")
public class Restaurant {

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "owner_user_id", nullable = false, length = 64)
    private String ownerUserId;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private double lat;

    @Column(nullable = false)
    private double lng;

    @Column(length = 500)
    private String address;

    @Column(nullable = false)
    private boolean active = true;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public Restaurant() {}

    public Restaurant(String id, String ownerUserId, String name, double lat, double lng, String address) {
        this.id = id;
        this.ownerUserId = ownerUserId;
        this.name = name;
        this.lat = lat;
        this.lng = lng;
        this.address = address;
        this.active = true;
        this.createdAt = Instant.now();
    }

    public String getId() { return id; }
    public String getOwnerUserId() { return ownerUserId; }
    public String getName() { return name; }
    public double getLat() { return lat; }
    public double getLng() { return lng; }
    public String getAddress() { return address; }
    public boolean isActive() { return active; }
    public Instant getCreatedAt() { return createdAt; }
}
