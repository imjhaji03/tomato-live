package com.tomato.live.location;

import java.time.OffsetDateTime;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.auth.AuthenticatedActor.Role;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RiderLocations {
    private final JdbcClient jdbc;

    public RiderLocations(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Update(String status,
                         @JsonProperty("received_at") @Schema(format = "date-time") String receivedAt) {}

    @Transactional
    public Update ingest(AuthenticatedActor actor, UUID rider, LocationPing ping) {
        if (actor.role() != Role.RIDER || !actor.owns(rider)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        var deviceTime = ping.validatedDeviceTime();
        // Actor first, then rider profile and finally the location row.
        if (jdbc.sql("""
                SELECT id FROM tomato.actors WHERE id=? AND role='RIDER' AND enabled FOR SHARE
                """).param(rider).query(UUID.class).optional().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (jdbc.sql("SELECT actor_id FROM tomato.riders WHERE actor_id=? FOR KEY SHARE")
                .param(rider).query(UUID.class).optional().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        // device_at is the most recent timestamped-ping watermark, even after an untimestamped ping.
        // PostgreSQL evaluates the conflict condition against the locked current row.
        var accepted = jdbc.sql("""
                INSERT INTO tomato.rider_locations AS current (rider_id,position,device_at)
                VALUES (?,tomato.geo_point(?,?),?)
                ON CONFLICT (rider_id) DO UPDATE
                SET position=excluded.position,
                    device_at=coalesce(excluded.device_at,current.device_at),
                    received_at=clock_timestamp()
                WHERE excluded.device_at IS NULL OR current.device_at IS NULL
                    OR excluded.device_at > current.device_at
                RETURNING received_at
                """).params(rider, ping.lng().doubleValue(), ping.lat().doubleValue(), deviceTime)
                .query((rs, row) -> rs.getObject(1, OffsetDateTime.class)).optional();
        if (accepted.isPresent()) {
            return response("accepted", accepted.get());
        }

        // The conflict path locks the row even if its WHERE condition rejects the write.
        var unchanged = jdbc.sql("SELECT received_at FROM tomato.rider_locations WHERE rider_id=?")
                .param(rider).query((rs, row) -> rs.getObject(1, OffsetDateTime.class)).single();
        return response("ignored", unchanged);
    }

    private static Update response(String status, OffsetDateTime receivedAt) {
        return new Update(status, receivedAt.toInstant().toString());
    }
}
