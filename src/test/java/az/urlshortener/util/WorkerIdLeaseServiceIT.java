package az.urlshortener.util;

import az.urlshortener.config.UrlShortenerProperties;
import az.urlshortener.exception.WorkerIdUnavailableException;

import java.net.URI;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Against the Redis from docker/docker-compose.yml, with a key prefix of its own. */
class WorkerIdLeaseServiceIT {

    private final String prefix = "it:" + UUID.randomUUID() + ":worker:";

    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redis;

    @BeforeEach
    void connect() {
        connectionFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 6381));
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
        redis = new StringRedisTemplate(connectionFactory);
    }

    @AfterEach
    void cleanUp() {
        Set<String> keys = redis.keys(prefix + "*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
        connectionFactory.destroy();
    }

    private WorkerIdLeaseService service(SnowflakeIdGenerator generator, Duration ttl) {
        var properties = new UrlShortenerProperties(URI.create("http://localhost"),
                new UrlShortenerProperties.Snowflake(ttl, ttl.dividedBy(3), prefix), false);
        return new WorkerIdLeaseService(redis, generator, properties);
    }

    @Test
    void twoInstancesGetDifferentWorkerIds() {
        var genA = new SnowflakeIdGenerator();
        var genB = new SnowflakeIdGenerator();
        var a = service(genA, Duration.ofSeconds(30));
        var b = service(genB, Duration.ofSeconds(30));

        a.tick();
        b.tick();

        assertThat(a.workerId()).isBetween(0L, 1023L);
        assertThat(b.workerId()).isBetween(0L, 1023L).isNotEqualTo(a.workerId());
        assertThat(SnowflakeIdGenerator.workerIdOf(genA.nextId())).isEqualTo(a.workerId());
        assertThat(SnowflakeIdGenerator.workerIdOf(genB.nextId())).isEqualTo(b.workerId());
    }

    @Test
    void acquireRecordsTheReservedBoundAndTtl() {
        var service = service(new SnowflakeIdGenerator(), Duration.ofSeconds(30));
        long before = System.currentTimeMillis();

        service.tick();

        long id = service.workerId();
        long bound = Long.parseLong(redis.opsForValue().get(prefix + id + ":bound"));
        assertThat(bound).isBetween(before + 30_000, System.currentTimeMillis() + 30_000);
        assertThat(redis.getExpire(prefix + id)).isBetween(25L, 30L);
        assertThat(redis.getExpire(prefix + id + ":bound")).isEqualTo(-1L); // never expires
    }

    @Test
    void lostLeaseStopsTheGeneratorAndMovesToAnotherWorkerId() {
        var generator = new SnowflakeIdGenerator();
        var service = service(generator, Duration.ofSeconds(30));
        service.tick();
        long original = service.workerId();

        // While "paused", the lease expired and another instance took the worker id.
        redis.opsForValue().set(prefix + original, "someone-else");
        service.tick();

        assertThat(service.workerId()).isNotEqualTo(original).isBetween(0L, 1023L);
        assertThat(SnowflakeIdGenerator.workerIdOf(generator.nextId())).isEqualTo(service.workerId());
        assertThat(redis.opsForValue().get(prefix + original)).isEqualTo("someone-else"); // not touched
    }

    @Test
    void withoutRenewalTheGeneratorStopsBeforeRedisFreesTheId() throws InterruptedException {
        var generator = new SnowflakeIdGenerator();
        var service = service(generator, Duration.ofSeconds(3)); // local validity: 3 s - 1 s margin
        service.tick();
        generator.nextId();

        Thread.sleep(2_100); // no tick: like a GC pause or a dead renewal thread

        assertThat(generator.isActive()).isFalse();
        assertThatThrownBy(generator::nextId).isInstanceOf(WorkerIdUnavailableException.class);
        // Redis still holds the lease for ~1 s more: nobody else can have this id while we might still use it.
        assertThat(redis.hasKey(prefix + service.workerId())).isTrue();
    }

    @Test
    void renewalExtendsTheLease() throws InterruptedException {
        var generator = new SnowflakeIdGenerator();
        var service = service(generator, Duration.ofSeconds(3));
        service.tick();

        for (int i = 0; i < 4; i++) {
            Thread.sleep(1_000);
            service.tick();
        }

        assertThat(generator.isActive()).isTrue();
        generator.nextId();
    }

    @Test
    void gracefulReleaseFreesTheIdAndLowersTheBound() {
        var generator = new SnowflakeIdGenerator();
        var service = service(generator, Duration.ofSeconds(30));
        service.start();
        long id = service.workerId();
        long lastUsed = SnowflakeIdGenerator.timestampOf(generator.nextId());

        service.stop();

        assertThat(redis.hasKey(prefix + id)).isFalse();
        assertThat(Long.parseLong(redis.opsForValue().get(prefix + id + ":bound"))).isEqualTo(lastUsed);
        assertThatThrownBy(generator::nextId).isInstanceOf(WorkerIdUnavailableException.class);
    }

    @Test
    void stopDoesNotDeleteALeaseThatIsNoLongerOurs() {
        var service = service(new SnowflakeIdGenerator(), Duration.ofSeconds(30));
        service.start();
        long id = service.workerId();
        redis.opsForValue().set(prefix + id, "someone-else");

        service.stop();

        assertThat(redis.opsForValue().get(prefix + id)).isEqualTo("someone-else");
    }
}
