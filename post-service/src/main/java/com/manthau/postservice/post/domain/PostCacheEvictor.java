package com.manthau.postservice.post.domain;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/** Evicts the cached post detail after the surrounding transaction commits (never on rollback). */
@Component
@RequiredArgsConstructor
@Slf4j
public class PostCacheEvictor {

    private final RedisTemplate<String, Object> redisTemplate;

    public void evictAfterCommit(UUID postId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            evict(postId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                evict(postId);
            }
        });
    }

    private void evict(UUID postId) {
        try {
            redisTemplate.delete("post:" + postId);
        } catch (RuntimeException e) {
            log.warn("Cache eviction failed for post {} (entry expires by TTL): {}", postId, e.getMessage());
        }
    }
}
