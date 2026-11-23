package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.SeckillRequest;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface SeckillRequestMapper extends BaseMapper<SeckillRequest> {

    @Select("SELECT * FROM tb_seckill_request WHERE user_id = #{userId} AND voucher_id = #{voucherId} "
            + "AND status IN (0,1,4) ORDER BY created_at DESC LIMIT 1")
    SeckillRequest findLatestActive(@Param("userId") Long userId, @Param("voucherId") Long voucherId);

    @Update("UPDATE tb_seckill_request SET status = 1, order_id = #{orderId} "
            + "WHERE request_id = #{requestId} AND status IN (0,4)")
    int markCreated(@Param("requestId") String requestId, @Param("orderId") Long orderId);

    @Update("UPDATE tb_seckill_request SET status = 2, reason = #{reason} "
            + "WHERE request_id = #{requestId} AND status IN (0,4)")
    int markFailed(@Param("requestId") String requestId, @Param("reason") String reason);

    @Update("UPDATE tb_seckill_request SET status = 3, reason = #{reason} "
            + "WHERE request_id = #{requestId} AND status IN (0,1,4)")
    int markCancelled(@Param("requestId") String requestId, @Param("reason") String reason);

    @Update("UPDATE tb_seckill_request SET status = 4 WHERE request_id = #{requestId} AND status = 0")
    int markSendingUnknown(@Param("requestId") String requestId);

    @Select("SELECT * FROM tb_seckill_request WHERE status = #{status} AND updated_at <= #{before} "
            + "ORDER BY updated_at LIMIT #{limit}")
    List<SeckillRequest> findStale(@Param("status") int status,
                                   @Param("before") LocalDateTime before,
                                   @Param("limit") int limit);

    @Select("SELECT COUNT(1) FROM tb_seckill_request WHERE status = #{status}")
    int countByStatus(@Param("status") int status);
}
