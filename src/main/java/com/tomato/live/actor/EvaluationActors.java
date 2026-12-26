package com.tomato.live.actor;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import com.tomato.live.auth.ActorTokens;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.auth.AuthenticatedActor.Role;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EvaluationActors {
    private static final int BATCH = 250;
    private final JdbcTemplate jdbc;
    private final ActorTokens tokens;

    public EvaluationActors(JdbcTemplate jdbc, ActorTokens tokens) {
        this.jdbc = jdbc;
        this.tokens = tokens;
    }

    @Transactional
    public EvaluationResponse generate(EvaluationRequest request) {
        var riders = identities(request.riders(), Role.RIDER);
        var restaurants = identities(request.restaurants(), Role.RESTAURANT);
        var customers = identities(request.customers(), Role.CUSTOMER);
        var actors = Stream.of(riders, restaurants, customers).flatMap(List::stream).toList();
        jdbc.batchUpdate("INSERT INTO tomato.actors(id,role,evaluation) VALUES (?,?,true)",
                actors, BATCH, (ps, actor) -> {
                    ps.setObject(1, actor.id());
                    ps.setString(2, actor.role().name());
                });
        jdbc.batchUpdate("INSERT INTO tomato.riders(actor_id,capacity,available) VALUES (?,?,true)",
                riders, BATCH, (ps, actor) -> {
                    ps.setObject(1, actor.id());
                    ps.setInt(2, request.riderCapacity());
                });
        // Project a random bearing and distance on the spheroid, including near the date line.
        jdbc.batchUpdate("""
                INSERT INTO tomato.restaurants(actor_id,location)
                VALUES (?, public.ST_Project(tomato.geo_point(?,?), 500*sqrt(random()), 2*pi()*random()))
                """, restaurants, BATCH, (ps, actor) -> position(ps, actor, request.near()));
        jdbc.batchUpdate("""
                INSERT INTO tomato.rider_locations(rider_id,position)
                VALUES (?, public.ST_Project(tomato.geo_point(?,?), 500*sqrt(random()), 2*pi()*random()))
                """, riders, BATCH, (ps, actor) -> position(ps, actor, request.near()));

        return new EvaluationResponse(
                riders.stream().map(a -> new EvaluationResponse.Rider(a.id(), tokens.issue(a),
                        request.riderCapacity())).toList(),
                restaurants.stream().map(this::credential).toList(),
                customers.stream().map(this::credential).toList());
    }

    private static List<AuthenticatedActor> identities(int count, Role role) {
        return IntStream.range(0, count).mapToObj(i -> new AuthenticatedActor(UUID.randomUUID(), role)).toList();
    }

    private static void position(PreparedStatement ps, AuthenticatedActor actor, EvaluationRequest.Near near)
            throws SQLException {
        ps.setObject(1, actor.id());
        ps.setDouble(2, near.lng());
        ps.setDouble(3, near.lat());
    }

    private EvaluationResponse.Actor credential(AuthenticatedActor actor) {
        return new EvaluationResponse.Actor(actor.id(), tokens.issue(actor));
    }
}
