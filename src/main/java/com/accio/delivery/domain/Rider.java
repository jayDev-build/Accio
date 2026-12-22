package com.accio.delivery.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "riders")
public class Rider {

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "user_id", nullable = false, unique = true, length = 64)
    private String userId;

    @Column(nullable = false)
    private int capacity = 2;

    @Column(name = "active_order_count", nullable = false)
    private int activeOrderCount = 0;

    @Column(nullable = false)
    private boolean online = false;

    @Column(name = "last_lat")
    private Double lastLat;

    @Column(name = "last_lng")
    private Double lastLng;

    @Column(name = "last_seen_at")
    private Instant lastSeenAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public Rider() {}

    public Rider(String id, String userId, int capacity) {
        this.id = id;
        this.userId = userId;
        this.capacity = capacity;
        this.activeOrderCount = 0;
        this.online = false;
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    public String getId() { return id; }
    public String getUserId() { return userId; }
    public int getCapacity() { return capacity; }
    public void setCapacity(int capacity) { this.capacity = capacity; }
    public int getActiveOrderCount() { return activeOrderCount; }
    public void setActiveOrderCount(int activeOrderCount) {
        this.activeOrderCount = Math.max(0, activeOrderCount);
        this.updatedAt = Instant.now();
    }
    public boolean isOnline() { return online; }
    public void setOnline(boolean online) {
        this.online = online;
        this.updatedAt = Instant.now();
    }
    public Double getLastLat() { return lastLat; }
    public Double getLastLng() { return lastLng; }
    public Instant getLastSeenAt() { return lastSeenAt; }
    public void recordPing(double lat, double lng, Instant seenAt) {
        this.lastLat = lat;
        this.lastLng = lng;
        this.lastSeenAt = seenAt;
        this.online = true;
        this.updatedAt = seenAt;
    }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
