package com.tomato.live.dispatch;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Shared PostGIS projection for the rider route and the customer's single snapshot query. */
public final class RoutePlanner {
    private RoutePlanner() {}

    public record Stop(@JsonProperty("order_id") UUID orderId, String type, double lat, double lng) {}
    public record Route(List<Stop> stops) {}

    // o is the requested order, a its assignment and l the rider location.
    public static final String PEER = """
            LEFT JOIN LATERAL (
                SELECT other.* FROM tomato.delivery_assignments peer
                JOIN tomato.orders other ON other.id=peer.order_id
                WHERE peer.rider_id=a.rider_id AND peer.released_at IS NULL AND peer.order_id<>o.id
                  AND :batching
                LIMIT 1
            ) b ON true
            """;

    public static final String MATRIX = """
            b.id AS peer_id, b.status AS peer_status,
            public.ST_Distance(l.position,o.pickup) AS rp,
            public.ST_Distance(l.position,o.destination) AS rd,
            public.ST_Distance(l.position,b.pickup) AS rq,
            public.ST_Distance(l.position,b.destination) AS re,
            public.ST_Distance(o.pickup,o.destination) AS pd,
            public.ST_Distance(b.pickup,b.destination) AS qe,
            public.ST_Distance(o.pickup,b.pickup) AS pq,
            public.ST_Distance(o.pickup,b.destination) AS pe,
            public.ST_Distance(o.destination,b.pickup) AS dq,
            public.ST_Distance(o.destination,b.destination) AS de
            """;

    // Indices 0,1 = pickup/drop of o, 2,3 = pickup/drop of b, 4 = rider.
    private static final int[][] SEQUENCES = {
            {0,1,2,3}, {0,2,1,3}, {0,2,3,1}, {2,3,0,1}, {2,0,3,1}, {2,0,1,3}
    };

    private record Plan(List<Integer> stops, double total, double toOrder) {}

    private static Plan plan(ResultSet rs) throws SQLException {
        UUID peer = rs.getObject("peer_id", UUID.class);
        boolean picked = "PICKED_UP".equals(rs.getString("status"));
        boolean peerPicked = "PICKED_UP".equals(rs.getString("peer_status"));
        if (peer == null) {
            double distance = picked ? rs.getDouble("rd") : rs.getDouble("rp") + rs.getDouble("pd");
            return new Plan(picked ? List.of(1) : List.of(0,1), distance, distance);
        }
        double[][] distances = {
                {0, rs.getDouble("pd"), rs.getDouble("pq"), rs.getDouble("pe")},
                {rs.getDouble("pd"), 0, rs.getDouble("dq"), rs.getDouble("de")},
                {rs.getDouble("pq"), rs.getDouble("dq"), 0, rs.getDouble("qe")},
                {rs.getDouble("pe"), rs.getDouble("de"), rs.getDouble("qe"), 0},
                {rs.getDouble("rp"), rs.getDouble("rd"), rs.getDouble("rq"), rs.getDouble("re")}
        };
        // Enumerate in canonical UUID order so both customers resolve ties identically.
        int flip = rs.getObject("id", UUID.class).compareTo(peer) < 0 ? 0 : 2;
        Plan best = null;
        for (int[] sequence : SEQUENCES) {
            var stops = new ArrayList<Integer>();
            double total = 0, toOrder = 0;
            int previous = 4;
            for (int index : sequence) {
                int next = index ^ flip;
                if ((next == 0 && picked) || (next == 2 && peerPicked)) {
                    continue;
                }
                total += distances[previous][next];
                if (next == 1) {
                    toOrder = total;
                }
                stops.add(next);
                previous = next;
            }
            if (best == null || total < best.total()) {
                best = new Plan(stops, total, toOrder);
            }
        }
        return best;
    }

    public static double remainingMeters(ResultSet rs) throws SQLException {
        return plan(rs).toOrder();
    }

    static Route route(ResultSet rs) throws SQLException {
        var stops = new ArrayList<Stop>();
        for (int i : plan(rs).stops()) {
            stops.add(new Stop(rs.getObject(i < 2 ? "id" : "peer_id", UUID.class),
                    i % 2 == 0 ? "PICKUP" : "DELIVERY", rs.getDouble("lat" + i), rs.getDouble("lng" + i)));
        }
        return new Route(List.copyOf(stops));
    }
}
