package io.github.ryucho7.ticketflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.redisson.api.RBucket;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import io.github.ryucho7.ticketflow.AvailabilityApi.Snapshot;

/** 참고용 집계에만 적용한다. 대기열, 선점 잠금 및 결제에는 이 우회 정책을 적용하지 않는다. */
@Service
public class AvailabilityCache {
    static final String KEY = "tf:summary:v1:all";
    static final long TTL_MS = 3000;
    private static final long LOCAL_MS = 250;
    private static final long RETRY_MS = 2000;
    private static final long WAIT_MS = 80;
    private static final List<String> SHOWS = Concert.ALL.stream().map(Concert::id).sorted().toList();

    private final boolean enabled;
    private final RBucket<String> bucket;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private volatile Entry local;
    // 복구 시점은 갱신 잠금을 가진 스레드만 읽고 쓴다.
    private long retryAt = System.nanoTime();
    private record Entry(Snapshot data, long until) {}

    public AvailabilityCache(Gate gate, ObjectMapper json, MeterRegistry metrics,
                             @Value("${ticket.summary-cache:true}") boolean enabled) {
        this.bucket = gate.redis.getBucket(KEY, StringCodec.INSTANCE);
        // 캐시에 필드가 빠졌을 때 기본값 0으로 해석하지 않는다. 전역 API 설정은 유지한다.
        this.json = json.copy()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.metrics = metrics;
        this.enabled = enabled;
    }

    /** 한 JVM에서 같은 시각에 몰린 요청은 한 번의 갱신 결과를 공유한다. */
    Snapshot read(Supplier<Snapshot> loader) {
        if (!enabled) return load(loader);
        Entry hit = local;
        if (fresh(hit)) return localHit(hit);
        synchronized (this) {
            if (fresh(local)) return localHit(local);
            Snapshot value = null;
            if (System.nanoTime() - retryAt >= 0) value = fetch();
            else count("bypass");
            if (value == null) {
                value = load(loader);
                if (System.nanoTime() - retryAt >= 0) save(value);
            }
            // Redis에서 가져온 오래된 값의 수명을 250ms 더 연장하지 않는다.
            long until = Math.min(System.currentTimeMillis() + LOCAL_MS, value.sampledAtMs() + TTL_MS);
            local = new Entry(value, until);
            return value;
        }
    }

    /** 시스템 시각이 뒤로 바뀌면 미래 시각의 집계도 재사용하지 않는다. */
    private boolean fresh(Entry entry) {
        long now = System.currentTimeMillis();
        return entry != null && entry.data.sampledAtMs() <= now && now < entry.until;
    }

    private Snapshot localHit(Entry entry) {
        count("local");
        return entry.data;
    }

    /** DB 장애는 캐시 오류로 처리하지 않는다. 잘못된 0석이나 과거 값을 대신 반환하지 않는다. */
    private Snapshot load(Supplier<Snapshot> loader) {
        count("db");
        return loader.get();
    }

    /** 누락, 형식 오류, 오래된 데이터는 모두 원본으로 돌아간다. */
    private Snapshot fetch() {
        try {
            String text = bucket.getAsync().get(WAIT_MS, TimeUnit.MILLISECONDS);
            if (text == null) {
                count("miss");
                return null;
            }
            if (text.length() <= 1024) {
                Snapshot value = json.readValue(text, Snapshot.class);
                long now = System.currentTimeMillis();
                // 네트워크 전송 직전에 TTL이 남았더라도 수신 시각 기준으로 다시 판정한다.
                if (value != null && value.sampledAtMs() <= now - TTL_MS) {
                    count("expired");
                    return null;
                }
                if (valid(value, now)) {
                    count("redis");
                    return new Snapshot(value.sampledAtMs(), List.copyOf(value.shows()));
                }
            }
            count("invalid");
        } catch (JsonProcessingException badData) {
            count("invalid");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            pause();
        } catch (ExecutionException | TimeoutException | RedisException offline) {
            pause();
        }
        return null;
    }

    /** 버전이 맞지 않는 공연 구성, 음수, 총좌석 초과와 만료된 집계를 거른다. */
    static boolean valid(Snapshot v, long now) {
        if (v == null || v.sampledAtMs() > now || v.sampledAtMs() <= now - TTL_MS ||
            v.shows() == null || v.shows().size() != SHOWS.size()) return false;
        for (int i = 0; i < SHOWS.size(); i++) {
            var row = v.shows().get(i);
            if (row == null || !SHOWS.get(i).equals(row.show()) || row.total() != 48 ||
                row.free() < 0 || row.free() > row.total()) return false;
        }
        return true;
    }

    /** 저장 실패도 이미 성공한 DB 조회에 영향을 주지 않는다. 키에 항상 남은 수명만 설정한다. */
    private void save(Snapshot value) {
        long now = System.currentTimeMillis();
        if (!valid(value, now)) return;
        try {
            Duration ttl = Duration.ofMillis(value.sampledAtMs() + TTL_MS - now);
            bucket.setAsync(json.writeValueAsString(value), ttl).get(WAIT_MS, TimeUnit.MILLISECONDS);
            count("store");
        } catch (JsonProcessingException badData) {
            count("invalid");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            pause();
        } catch (ExecutionException | TimeoutException | RedisException offline) {
            pause();
        }
    }

    /** Redis 연결 이상 시 매 요청이 타임아웃을 기다리지 않도록 다음 시도까지 쉰다. */
    private void pause() {
        retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RETRY_MS);
        count("error");
    }

    /** 사용자 식별자와 검색어는 지표에 남기지 않는다. */
    private void count(String result) {
        metrics.counter("ticket.summary.cache", "result", result).increment();
    }
}
