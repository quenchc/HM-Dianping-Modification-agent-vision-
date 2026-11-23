package com.hmdp.seckill;

import com.hmdp.entity.SeckillRequest;
import com.hmdp.mapper.SeckillRequestMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/** 秒杀请求事实表读写；所有状态变更都用 SQL 的 WHERE status 做 CAS。 */
@Service
public class SeckillRequestService {

    @Resource
    private SeckillRequestMapper mapper;

    @Transactional
    public SeckillRequest createQueued(String requestId, Long userId, Long voucherId) {
        SeckillRequest request = new SeckillRequest();
        request.setRequestId(requestId);
        request.setUserId(userId);
        request.setVoucherId(voucherId);
        request.setStatus(SeckillRequestStatus.QUEUED.dbCode());
        request.setCreatedAt(LocalDateTime.now());
        request.setUpdatedAt(LocalDateTime.now());
        mapper.insert(request);
        return request;
    }

    public SeckillRequest get(String requestId) {
        return requestId == null ? null : mapper.selectById(requestId);
    }

    public SeckillRequest findLatestActive(Long userId, Long voucherId) {
        return mapper.findLatestActive(userId, voucherId);
    }

    public boolean markCreated(String requestId, Long orderId) {
        return requestId != null && mapper.markCreated(requestId, orderId) == 1;
    }

    public boolean markFailed(String requestId, String reason) {
        return requestId != null && mapper.markFailed(requestId, reason) == 1;
    }

    public boolean markCancelled(String requestId, String reason) {
        return requestId != null && mapper.markCancelled(requestId, reason) == 1;
    }

    public boolean markSendingUnknown(String requestId) {
        return requestId != null && mapper.markSendingUnknown(requestId) == 1;
    }

    public List<SeckillRequest> findStale(SeckillRequestStatus status, LocalDateTime before, int limit) {
        return mapper.findStale(status.dbCode(), before, limit);
    }

    public int countByStatus(SeckillRequestStatus status) {
        return mapper.countByStatus(status.dbCode());
    }
}
