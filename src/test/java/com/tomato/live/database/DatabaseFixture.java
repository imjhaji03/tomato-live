package com.tomato.live.database;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.TimeZone;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.postgresql.util.PSQLException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testcontainers
public abstract class DatabaseFixture {
    private static final String IMAGE =
            "postgis/postgis:17-3.6@sha256:1ac10b2551ba84ae05db8e7da477afcd0a3fede99bcb7705da2ee157390cb095";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"));

    private static final TimeZone ORIGINAL_ZONE = TimeZone.getDefault();
    protected static JdbcTemplate sql;
    protected static TransactionTemplate tx;
    static int upgraded;
    UUID customer;
    UUID restaurant;

    @BeforeAll
    static void upgradeFromV1() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        var admin = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        String password = UUID.randomUUID().toString();
        admin.execute("CREATE ROLE app LOGIN PASSWORD '" + password + "'");
        admin.execute("CREATE SCHEMA tomato AUTHORIZATION app");
        admin.execute("ALTER ROLE app SET search_path = tomato, public");

        var ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "app", password);
        var options = new Properties();
        options.setProperty("options", "-c lock_timeout=5000 -c statement_timeout=20000");
        ds.setConnectionProperties(options);
        sql = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setTimeout(25);

        Flyway initial = Flyway.configure().dataSource(ds).defaultSchema("tomato")
                .createSchemas(false).target("1").load();
        assertThat(initial.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(initial.info().current().getVersion().getVersion()).isEqualTo("1");
        Flyway latest = Flyway.configure().dataSource(ds).defaultSchema("tomato")
                .createSchemas(false).load();
        upgraded = latest.migrate().migrationsExecuted;
        latest.validate();
        assertThat(latest.migrate().migrationsExecuted).isZero();
    }

    @AfterAll
    static void restoreZone() {
        TimeZone.setDefault(ORIGINAL_ZONE);
    }

    @BeforeEach
    void fixtures() {
        // Only ever connected to the disposable container above.
        sql.execute("TRUNCATE tomato.actors, tomato.outbox CASCADE");
        customer = actor("CUSTOMER");
        restaurant = actor("RESTAURANT");
        sql.update("INSERT INTO restaurants(actor_id,location) VALUES (?, geo_point(77,23))", restaurant);
    }

    static String query(String name) throws IOException {
        return new ClassPathResource("sql/" + name + ".sql").getContentAsString(StandardCharsets.UTF_8);
    }

    static UUID id(String statement, Object... params) {
        return sql.queryForObject(statement, UUID.class, params);
    }

    static int count(String table) {
        return sql.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    static UUID actor(String role) {
        return id("INSERT INTO actors(role) VALUES (?) RETURNING id", role);
    }

    static UUID rider(int capacity) {
        UUID rider = actor("RIDER");
        sql.update("INSERT INTO riders(actor_id,capacity,available) VALUES (?,?,true)", rider, capacity);
        return rider;
    }

    UUID order(UUID owner, String key, String status, String amount) {
        return id("""
                INSERT INTO orders(customer_id,restaurant_id,pickup,destination,total,status,idempotency_key,request_hash)
                SELECT ?, actor_id, location, geo_point(77.01,23), ?::numeric, ?, ?, sha256('request')
                FROM restaurants WHERE actor_id = ? RETURNING id
                """, owner, amount, status, key, restaurant);
    }

    protected UUID ready() {
        return order(customer, UUID.randomUUID().toString(), "READY", "500");
    }

    static UUID offer(UUID order, UUID rider, int slot) {
        return id("""
                INSERT INTO delivery_offers(order_id,rider_id,slot_no,attempt)
                VALUES (?,?,?,1) RETURNING id
                """, order, rider, slot);
    }

    static void accept(UUID offer) {
        assertThat(sql.update("""
                UPDATE delivery_offers SET status='ACCEPTED', accepted_at=clock_timestamp() WHERE id=?
                """, offer)).isOne();
    }

    static void payment(String event, UUID order, String amount, String outcome) {
        sql.update("""
                INSERT INTO payment_events(provider_event_id,event_type,order_id,amount,outcome,payload_hash)
                VALUES (?,'payment.succeeded',?,?::numeric,?,sha256('payload'))
                """, event, order, amount, outcome);
    }

    protected static void enqueue(UUID order) {
        sql.update("INSERT INTO dispatch_jobs(order_id) VALUES (?)", order);
    }

    static void rejected(String state, String constraint, Runnable action) {
        var failure = assertThrows(DataAccessException.class, action::run);
        checkViolation(failure, state, constraint);
    }

    static void checkViolation(DataAccessException failure, String state, String constraint) {
        assertThat(failure.getMostSpecificCause()).isInstanceOf(PSQLException.class);
        var error = (PSQLException) failure.getMostSpecificCause();
        assertThat(error.getSQLState()).isEqualTo(state);
        if (constraint != null) {
            assertThat(error.getServerErrorMessage().getConstraint()).isEqualTo(constraint);
        }
    }
}
