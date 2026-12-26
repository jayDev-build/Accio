package com.accio.delivery;

import com.accio.delivery.common.ApiException;
import com.accio.delivery.domain.*;
import com.accio.delivery.dto.EvalDtos.ActorsRequest;
import com.accio.delivery.dto.EvalDtos.ActorsResponse;
import com.accio.delivery.dto.EvalDtos.GeoPoint;
import com.accio.delivery.repository.DispatchOfferRepository;
import com.accio.delivery.repository.OrderRepository;
import com.accio.delivery.repository.RiderRepository;
import com.accio.delivery.service.DispatchService;
import com.accio.delivery.service.EvalService;
import com.accio.delivery.service.RiderLocationStore;
import com.accio.delivery.service.SurgeService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DispatchConcurrencyTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private EvalService evalService;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private RiderRepository riderRepository;
    @Autowired
    private DispatchOfferRepository offerRepository;
    @Autowired
    private RiderLocationStore locationStore;
    @Autowired
    private DispatchService dispatchService;
    @Autowired
    private SurgeService surgeService;

    @Test
    void parallelAcceptNeverAssignsTwoRidersToSameOrder() throws Exception {
        ActorsResponse actors = evalService.createActors(
                new ActorsRequest(2, 1, 1, new GeoPoint(28.61, 77.20), 2));
        String r1 = actors.riders().get(0).id();
        String r2 = actors.riders().get(1).id();
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        Instant now = Instant.now();
        Order order = createReadyOrder(custId, restId, 28.62, 77.22);
        DispatchOffer off1 = new DispatchOffer("off_" + UUID.randomUUID().toString().substring(0, 12),
                order.getId(), r1, 0.5, now, now.plusSeconds(30));
        DispatchOffer off2 = new DispatchOffer("off_" + UUID.randomUUID().toString().substring(0, 12),
                order.getId(), r2, 0.6, now, now.plusSeconds(30));
        offerRepository.saveAll(List.of(off1, off2));

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        Future<?> f1 = pool.submit(() -> runAccept(start, r1, off1.getId(), successes, conflicts));
        Future<?> f2 = pool.submit(() -> runAccept(start, r2, off2.getId(), successes, conflicts));
        start.countDown();
        f1.get(10, TimeUnit.SECONDS);
        f2.get(10, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);
        Order updated = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(updated.getRiderId()).isIn(r1, r2);
    }

    @Test
    void tenRidersRaceOverHttpOnlyOneWins() throws Exception {
        int riderCount = 10;
        ActorsResponse actors = evalService.createActors(
                new ActorsRequest(riderCount, 1, 1, new GeoPoint(28.50, 77.10), 2));
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        Instant now = Instant.now();
        Order order = createReadyOrder(custId, restId, 28.51, 77.11);
        List<DispatchOffer> offers = new ArrayList<>();
        for (int i = 0; i < riderCount; i++) {
            String riderId = actors.riders().get(i).id();
            offers.add(new DispatchOffer("off_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                    order.getId(), riderId, 0.2 + (i * 0.05), now, now.plusSeconds(30)));
        }
        offerRepository.saveAll(offers);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(riderCount);
        AtomicInteger okCount = new AtomicInteger();
        AtomicInteger conflictCount = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < riderCount; i++) {
            String riderId = actors.riders().get(i).id();
            String token = actors.riders().get(i).token();
            String offerId = offers.get(i).getId();
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    MvcResult res = mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
                                    .header("Authorization", "Bearer " + token))
                            .andReturn();
                    int status = res.getResponse().getStatus();
                    if (status == 200) {
                        okCount.incrementAndGet();
                    } else if (status == 409) {
                        conflictCount.incrementAndGet();
                    }
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }));
        }

        start.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(okCount.get()).isEqualTo(1);
        assertThat(conflictCount.get()).isEqualTo(riderCount - 1);

        List<DispatchOffer> persisted = offerRepository.findByOrderId(order.getId());
        assertThat(persisted.stream().filter(o -> o.getStatus() == OfferStatus.ACCEPTED).count()).isEqualTo(1);
        assertThat(persisted.stream().filter(o -> o.getStatus() == OfferStatus.SUPERSEDED).count()).isEqualTo(riderCount - 1);
    }

    @Test
    void parallelDispatchOrderCreatesOnlyOnePendingOffer() throws Exception {
        ActorsResponse actors = evalService.createActors(
                new ActorsRequest(3, 1, 1, new GeoPoint(28.40, 77.00), 2));
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();
        Instant now = Instant.now();

        for (int i = 0; i < 3; i++) {
            String rid = actors.riders().get(i).id();
            double lat = 28.40 + (i * 0.001);
            double lng = 77.00 + (i * 0.001);
            Rider r = riderRepository.findById(rid).orElseThrow();
            r.recordPing(lat, lng, now);
            riderRepository.save(r);
            locationStore.updateLocation(rid, lat, lng, now);
        }

        Order order = createReadyOrder(custId, restId, 28.41, 77.01);
        int threads = 10;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger createdCount = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    Optional<DispatchOffer> offer = dispatchService.dispatchOrder(order.getId());
                    if (offer.isPresent()) {
                        createdCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }

        start.countDown();
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        List<DispatchOffer> pending = offerRepository.findByOrderId(order.getId()).stream()
                .filter(o -> o.getStatus() == OfferStatus.PENDING)
                .toList();
        assertThat(pending).hasSize(1);
        assertThat(createdCount.get()).isEqualTo(1);
    }

    @Test
    void parallelAcceptNeverExceedsRiderCapacity() throws Exception {
        ActorsResponse actors = evalService.createActors(
                new ActorsRequest(1, 1, 1, new GeoPoint(28.61, 77.20), 1));
        String riderId = actors.riders().get(0).id();
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        Instant now = Instant.now();
        Order o1 = createReadyOrder(custId, restId, 28.62, 77.21);
        Order o2 = createReadyOrder(custId, restId, 28.62, 77.21);
        DispatchOffer off1 = new DispatchOffer("off_" + UUID.randomUUID().toString().substring(0, 12),
                o1.getId(), riderId, 0.4, now, now.plusSeconds(30));
        DispatchOffer off2 = new DispatchOffer("off_" + UUID.randomUUID().toString().substring(0, 12),
                o2.getId(), riderId, 0.5, now, now.plusSeconds(30));
        offerRepository.saveAll(List.of(off1, off2));

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        Future<?> f1 = pool.submit(() -> runAccept(start, riderId, off1.getId(), successes, conflicts));
        Future<?> f2 = pool.submit(() -> runAccept(start, riderId, off2.getId(), successes, conflicts));
        start.countDown();
        f1.get(10, TimeUnit.SECONDS);
        f2.get(10, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);
        Rider rider = riderRepository.findById(riderId).orElseThrow();
        assertThat(rider.getActiveOrderCount()).isEqualTo(1);
    }

    @Test
    void expiredOfferMovesToNextNearestRider() {
        ActorsResponse actors = evalService.createActors(
                new ActorsRequest(2, 1, 1, new GeoPoint(28.6139, 77.2090), 2));
        String r1 = actors.riders().get(0).id();
        String r2 = actors.riders().get(1).id();
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        Instant now = Instant.now();
        Rider rider1 = riderRepository.findById(r1).orElseThrow();
        rider1.recordPing(28.6140, 77.2091, now);
        riderRepository.save(rider1);
        locationStore.updateLocation(r1, 28.6140, 77.2091, now);

        Rider rider2 = riderRepository.findById(r2).orElseThrow();
        rider2.recordPing(28.6200, 77.2150, now);
        riderRepository.save(rider2);
        locationStore.updateLocation(r2, 28.6200, 77.2150, now);

        Order order = createReadyOrder(custId, restId, 28.62, 77.22);
        DispatchOffer expired = new DispatchOffer("off_" + UUID.randomUUID().toString().substring(0, 12),
                order.getId(), r1, 0.1, now.minusSeconds(35), now.minusSeconds(5));
        offerRepository.save(expired);

        DispatchOffer nextOffer = dispatchService.dispatchOrder(order.getId()).orElseThrow();
        assertThat(nextOffer.getRiderId()).isEqualTo(r2);
        assertThat(offerRepository.findById(expired.getId()).orElseThrow().getStatus()).isEqualTo(OfferStatus.EXPIRED);
    }

    @Test
    void routeAwareBatchingMatchesSameDirectionAndRejectsOppositeRoute() {
        // Isolated coordinates far from other tests
        double restLat = 12.9716;
        double restLng = 77.5946;
        ActorsResponse actors = evalService.createActors(
                new ActorsRequest(1, 1, 1, new GeoPoint(restLat, restLng), 2));
        String riderId = actors.riders().get(0).id();
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        Instant now = Instant.now();
        Rider rider = riderRepository.findById(riderId).orElseThrow();
        rider.recordPing(restLat + 0.0002, restLng + 0.0002, now);
        rider.setActiveOrderCount(1);
        riderRepository.save(rider);
        locationStore.updateLocation(riderId, restLat + 0.0002, restLng + 0.0002, now);

        // Active order heading NORTH (~1.1 km north)
        Order activeOrder = createReadyOrder(custId, restId, restLat + 0.010, restLng);
        activeOrder.setRiderId(riderId);
        activeOrder.setAssignedAt(now);
        orderRepository.save(activeOrder);

        // Order heading SOUTH (~3.5 km south — opposite bearing & large dropoff gap) -> should NOT batch
        Order oppositeOrder = createReadyOrder(custId, restId, restLat - 0.032, restLng);
        Optional<DispatchOffer> oppositeOffer = dispatchService.dispatchOrder(oppositeOrder.getId());
        assertThat(oppositeOffer).isEmpty();

        // Order heading NORTH (~1.3 km north — same direction & close dropoff) -> SHOULD batch
        Order alignedOrder = createReadyOrder(custId, restId, restLat + 0.012, restLng + 0.001);
        Optional<DispatchOffer> alignedOffer = dispatchService.dispatchOrder(alignedOrder.getId());
        assertThat(alignedOffer).isPresent();
        assertThat(alignedOffer.get().getRiderId()).isEqualTo(riderId);
    }

    @Test
    void surgeDetectsHighDemandAndExpandsRadius() {
        // Isolated coordinates far from other tests (Mumbai)
        double lat = 19.0760;
        double lng = 72.8777;
        ActorsResponse actors = evalService.createActors(
                new ActorsRequest(1, 1, 1, new GeoPoint(lat, lng), 2));
        String riderId = actors.riders().get(0).id();
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        Instant now = Instant.now();
        Rider rider = riderRepository.findById(riderId).orElseThrow();
        rider.recordPing(lat, lng, now);
        riderRepository.save(rider);
        locationStore.updateLocation(riderId, lat, lng, now);

        // Create 4 unassigned READY orders vs 1 online rider -> high surge!
        for (int i = 0; i < 4; i++) {
            createReadyOrder(custId, restId, lat + 0.01, lng + 0.01);
        }

        SurgeService.SurgeSnapshot surge = surgeService.evaluateArea(lat, lng);
        assertThat(surge.readyUnassignedOrders()).isGreaterThanOrEqualTo(4);
        assertThat(surge.availableRiders()).isEqualTo(1);
        assertThat(surge.surgeMultiplier()).isGreaterThan(1.5);
        assertThat(surge.effectiveRadiusKm()).isGreaterThan(surge.radiusKm());
        assertThat(surge.surgeLevel()).isIn("HIGH", "CRITICAL");
    }

    @Test
    void reoffersOrderWhenAllPreviousOffersExpiredAndRiderComesBackOnline() {
        // Isolated coordinates (Pune)
        double lat = 18.5204;
        double lng = 73.8567;
        ActorsResponse actors = evalService.createActors(
                new ActorsRequest(2, 1, 1, new GeoPoint(lat, lng), 2));
        String r1 = actors.riders().get(0).id();
        String r2 = actors.riders().get(1).id();
        String restId = actors.restaurants().get(0).id();
        String custId = actors.customers().get(0).id();

        Instant now = Instant.now();
        Order order = createReadyOrder(custId, restId, lat + 0.01, lng + 0.01);

        // Both riders previously received offers that expired while they went offline
        DispatchOffer old1 = new DispatchOffer("off_" + UUID.randomUUID().toString().substring(0, 12),
                order.getId(), r1, 0.2, now.minusSeconds(120), now.minusSeconds(90));
        old1.setStatus(OfferStatus.EXPIRED);
        old1.setRespondedAt(now.minusSeconds(90));
        DispatchOffer old2 = new DispatchOffer("off_" + UUID.randomUUID().toString().substring(0, 12),
                order.getId(), r2, 0.4, now.minusSeconds(80), now.minusSeconds(50));
        old2.setStatus(OfferStatus.EXPIRED);
        old2.setRespondedAt(now.minusSeconds(50));
        offerRepository.saveAll(List.of(old1, old2));

        // While both are offline, no offer can be created
        assertThat(dispatchService.dispatchOrder(order.getId())).isEmpty();

        // Rider 2 comes back online with a fresh ping after expiry -> gets re-offered immediately!
        Rider rider2 = riderRepository.findById(r2).orElseThrow();
        rider2.recordPing(lat + 0.001, lng + 0.001, now);
        riderRepository.save(rider2);
        locationStore.updateLocation(r2, lat + 0.001, lng + 0.001, now);

        DispatchOffer reoffer = dispatchService.dispatchOrder(order.getId()).orElseThrow();
        assertThat(reoffer.getRiderId()).isEqualTo(r2);
        assertThat(reoffer.getStatus()).isEqualTo(OfferStatus.PENDING);
        assertThat(reoffer.getId()).isNotEqualTo(old2.getId());
    }

    private void runAccept(CountDownLatch start, String riderId, String offerId,
                           AtomicInteger successes, AtomicInteger conflicts) {
        try {
            start.await();
            dispatchService.acceptOffer(riderId, offerId);
            successes.incrementAndGet();
        } catch (ApiException ex) {
            conflicts.incrementAndGet();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Order createReadyOrder(String customerId, String restaurantId, double dropLat, double dropLng) {
        Instant now = Instant.now();
        Order o = new Order();
        o.setId("ord_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        o.setCustomerId(customerId);
        o.setRestaurantId(restaurantId);
        o.setIdempotencyKey("idem_" + UUID.randomUUID());
        o.setRequestHash("hash_" + UUID.randomUUID());
        o.setStatus(OrderStatus.READY);
        o.setPaymentStatus(PaymentStatus.PAID);
        o.setTotal(new BigDecimal("199.00"));
        o.setDropoffLat(dropLat);
        o.setDropoffLng(dropLng);
        o.setPlacedAt(now);
        o.setPaidAt(now);
        o.setAcceptedAt(now);
        o.setReadyAt(now);
        o.setUpdatedAt(now);
        return orderRepository.save(o);
    }
}
