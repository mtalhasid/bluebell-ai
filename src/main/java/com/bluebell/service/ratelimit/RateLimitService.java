package com.bluebell.service.ratelimit;

import com.bluebell.config.ChatProperties;
import com.bluebell.exception.AppException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class RateLimitService {

    private static final Duration WINDOW = Duration.ofHours(24);
    private static final DefaultRedisScript<String> CHECK_AND_INCREMENT = new DefaultRedisScript<>("""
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
    private static final DefaultRedisScript<Long> REFUND_CHAT_LIMIT = new DefaultRedisScript<>("""
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            if current <= 0 then
                return current
            end
            return redis.call('DECRBY', KEYS[1], ARGV[1])
            """, Long.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final ChatProperties chatProperties;

    public boolean checkChatLimit(UUID userId, int credits) {
        if (credits <= 0) {
            throw new IllegalArgumentException("Chat credits must be greater than zero");
        }
        String key = "rl:chat:" + userId;
        try {
            String result = stringRedisTemplate.execute(
                    CHECK_AND_INCREMENT,
                    List.of(key),
                    Integer.toString(chatProperties.dailyLimit()),
                    Integer.toString(credits),
                    Long.toString(WINDOW.toSeconds()));
            if (result == null) {
                throw new IllegalStateException("Redis returned no chat limit result");
            }

            String[] fields = result.split("\\|", -1);
            if (fields.length != 3) {
                throw new IllegalStateException("Redis returned an invalid chat limit result");
            }
            long count = Long.parseLong(fields[1]);
            long ttl = Long.parseLong(fields[2]);
            if ("0".equals(fields[0])) {
                long retryAfterSeconds = Math.max(1, ttl);
                log.warn("Rate limit exceeded for user {}: {} credits used in 24h", userId, count);
                throw new AppException(
                        "Daily chat limit reached (" + chatProperties.dailyLimit()
                                + " credits per 24 hours). Try again in " + retryAfterSeconds + " seconds.",
                        HttpStatus.TOO_MANY_REQUESTS,
                        retryAfterSeconds
                );
            }
            log.debug("Rate limit check passed for user {}: {}/{} credits used",
                    userId, count, chatProperties.dailyLimit());
            return true;
        } catch (AppException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Rate limit Redis check failed for user {}, allowing request: {}", userId, e.getMessage());
            return false;
        }
    }

    public void refundChatLimit(UUID userId, int credits) {
        if (credits <= 0) {
            throw new IllegalArgumentException("Chat credits must be greater than zero");
        }
        Long count = stringRedisTemplate.execute(
                REFUND_CHAT_LIMIT,
                List.of("rl:chat:" + userId),
                Integer.toString(credits));
        if (count == null) {
            throw new IllegalStateException("Redis returned no chat limit refund result");
        }
    }
}
