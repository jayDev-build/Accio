package com.accio.delivery.common;

public final class GeoUtils {

    private static final double EARTH_RADIUS_KM = 6371.0088;

    private GeoUtils() {}

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    /**
     * Initial forward bearing (degrees in [0, 360)) from point 1 to point 2.
     */
    public static double bearingDegrees(double lat1, double lng1, double lat2, double lng2) {
        double phi1 = Math.toRadians(lat1);
        double phi2 = Math.toRadians(lat2);
        double dLng = Math.toRadians(lng2 - lng1);
        double y = Math.sin(dLng) * Math.cos(phi2);
        double x = Math.cos(phi1) * Math.sin(phi2) - Math.sin(phi1) * Math.cos(phi2) * Math.cos(dLng);
        double deg = Math.toDegrees(Math.atan2(y, x));
        return (deg + 360.0) % 360.0;
    }

    /**
     * Smallest angular difference between two bearings in degrees ([0, 180]).
     */
    public static double angleDiffDegrees(double b1, double b2) {
        double diff = Math.abs(b1 - b2) % 360.0;
        return diff > 180.0 ? 360.0 - diff : diff;
    }

    public static int estimateEtaSeconds(double distanceKm, double averageSpeedKmh) {
        double speed = Math.max(averageSpeedKmh, 1.0);
        double hours = distanceKm / speed;
        return Math.max(30, (int) Math.round(hours * 3600.0));
    }

    public static double roundKm(double km) {
        return Math.round(km * 1000.0) / 1000.0;
    }

    public static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
