package com.bluebell.service.quota;

import com.bluebell.config.ChatProperties;
import com.bluebell.exception.AppException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class ChatQuotaService {

    private static final String QUOTA_KEY_PREFIX = "rl:chat:";
    private static final String REFUND_IDEMPOTENCY_PREFIX = "rl:chat:refund:";
    private static final Duration WINDOW = Duration.ofHours(24);

    private static final DefaultRedisScript<String> CONSUME_CREDITS_SCRIPT = new DefaultRedisScript<>("""
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            local limit = tonumber(ARGV[1])
            local credits = tonumber(ARGV[2])
            if current + credits > limit then
                return '0|' .. current .. '|' .. redis.call('TTL', KEYS[1])
            end
            if redis.call('EXISTS', KEYS[1]) == 0 then
                redis.call('SET', KEYS[1], tostring(credits), 'EX', ARGV[3])
                return '1|' .. credits .. '|' .. ARGV[3]
            end
            local updated = redis.call('INCRBY', KEYS[1], credits)
            return '1|' .. updated .. '|' .. redis.call('TTL', KEYS[1])
            """, String.class);

    // Idempotent per-request refund capped at zero so counters never go negative or over-refund
    private static final DefaultRedisScript<Long> REFUND_CREDITS_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[2]) == 1 then
                return tonumber(redis.call('GET', KEYS[1]) or '0')
            end
            redis.call('SET', KEYS[2], ARGV[1], 'EX', ARGV[2])
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            if current <= 0 then
                return 0
            end
            local deduct = math.min(current, tonumber(ARGV[1]))
            return redis.call('DECRBY', KEYS[1], deduct)
            """, Long.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final ChatProperties chatProperties;

    public int creditsForStyle(String responseStyle) {
        return "detailed".equalsIgnoreCase(responseStyle == null ? "" : responseStyle.trim()) ? 3 : 1;
    }

    public boolean consumeCredits(UUID userId, int credits) {
        if (credits <= 0) {
            throw new IllegalArgumentException("Chat credits must be greater than zero");
        }
        String key = QUOTA_KEY_PREFIX + userId;
        try {
            // step 1 - atomically check and increment user's 24h credit counter via Redis Lua
            String result = stringRedisTemplate.execute(
                    CONSUME_CREDITS_SCRIPT,
                    List.of(key),
                    Integer.toString(chatProperties.dailyLimit()),
                    Integer.toString(credits),
                    Long.toString(WINDOW.toSeconds()));
            if (result == null) {
                throw new IllegalStateException("Redis returned no chat quota result");
            }

            // step 2 - parse Lua output ("allowed|used|ttl") and reject with HTTP 429 if daily budget exceeded
            String[] fields = result.split("\\|", -1);
            if (fields.length != 3) {
                throw new IllegalStateException("Redis returned an invalid chat quota result");
            }
            long used = Long.parseLong(fields[1]);
            long ttl = Long.parseLong(fields[2]);
            if ("0".equals(fields[0])) {
                long retryAfterSeconds = Math.max(1, ttl);
                log.warn("Daily chat quota exceeded for user {}: {} credits used in 24h", userId, used);
                throw new AppException(
                        "Daily chat limit reached (" + chatProperties.dailyLimit()
                                + " credits per 24 hours). Try again in " + retryAfterSeconds + " seconds.",
                        HttpStatus.TOO_MANY_REQUESTS,
                        retryAfterSeconds
                );
            }
            log.debug("Chat quota check passed for user {}: {}/{} credits used",
                    userId, used, chatProperties.dailyLimit());
            return true;
        } catch (AppException e) {
            throw e;
        } catch (Exception e) {
            // step 3 - fail-open when Redis is unreachable so chat stays available (returns false so no refund runs later)
            log.warn("Chat quota Redis check failed for user {}, allowing request: {}", userId, e.getMessage());
            return false;
        }
    }

    public void refundCredits(UUID userId, UUID requestId, int credits) {
        if (credits <= 0) {
            throw new IllegalArgumentException("Chat credits must be greater than zero");
        }
        try {
            Long updated = stringRedisTemplate.execute(
                    REFUND_CREDITS_SCRIPT,
                    List.of(QUOTA_KEY_PREFIX + userId, REFUND_IDEMPOTENCY_PREFIX + requestId),
                    Integer.toString(credits),
                    Long.toString(WINDOW.toSeconds()));
            if (updated == null) {
                throw new IllegalStateException("Redis returned no chat quota refund result");
            }
        } catch (RuntimeException e) {
            log.error("Failed to refund {} chat credits for user {} (request {})",
                    credits, userId, requestId, e);
        }
    }
}