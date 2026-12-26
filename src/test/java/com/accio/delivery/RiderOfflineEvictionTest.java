package com.accio.delivery;

import com.accio.delivery.domain.Rider;
import com.accio.delivery.dto.EvalDtos.ActorsRequest;
import com.accio.delivery.dto.EvalDtos.ActorsResponse;
import com.accio.delivery.dto.EvalDtos.GeoPoint;
import com.accio.delivery.repository.RiderRepository;
import com.accio.delivery.service.EvalService;
import com.accio.delivery.service.RiderLocationStore;
import com.accio.delivery.service.RiderService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class RiderOfflineEvictionTest {

    @Autowired
    private EvalService evalService;
    @Autowired
    private RiderRepository riderRepository;
    @Autowired
    private RiderLocationStore locationStore;
    @Autowired
    private RiderService riderService;

    @Test
    void riderSilentOver60SecondsGoesOfflineAndExcludedFromSearch() {
        ActorsResponse actors = evalService.createActors(
                new ActorsRequest(2, 0, 0, new GeoPoint(28.6139, 77.2090), 2));
        String staleId = actors.riders().get(0).id();
        String activeId = actors.riders().get(1).id();

        Instant staleTime = Instant.now().minusSeconds(65);
        Rider stale = riderRepository.findById(staleId).orElseThrow();
        stale.recordPing(28.6140, 77.2090, staleTime);
        riderRepository.save(stale);
        locationStore.updateLocation(staleId, 28.6140, 77.2090, staleTime);

        Instant freshTime = Instant.now();
        Rider active = riderRepository.findById(activeId).orElseThrow();
        active.recordPing(28.6150, 77.2090, freshTime);
        riderRepository.save(active);
        locationStore.updateLocation(activeId, 28.6150, 77.2090, freshTime);

        riderService.evictStaleRiders();

        assertThat(riderRepository.findById(staleId).orElseThrow().isOnline()).isFalse();
        assertThat(riderRepository.findById(activeId).orElseThrow().isOnline()).isTrue();

        var nearby = locationStore.findNearbyOnlineRiders(28.6139, 77.2090, 5.0, 10, 60);
        assertThat(nearby).extracting(RiderLocationStore.NearbyRider::riderId)
                .contains(activeId)
                .doesNotContain(staleId);
    }
}
