package com.kll.deliverydispatch.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.kll.deliverydispatch.order.entity.DispatchOutboxMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface DispatchOutboxMapper extends BaseMapper<DispatchOutboxMessage> {

    @Delete("DELETE FROM dispatch_outbox WHERE order_id = #{orderId} AND status IN (0,2) AND event_type NOT LIKE 'V2:%'")
    int deletePendingByOrderId(@Param("orderId") Long orderId);

    @Select("""
            SELECT id, order_id, event_type, trace_id, status, created_at, published_at,
                   deliver_at, failures
            FROM dispatch_outbox WHERE status=0 AND available_at<=UTC_TIMESTAMP(6)
            ORDER BY available_at,id LIMIT #{limit}
            """)
    List<DispatchOutboxMessage> candidates(@Param("limit") int limit);

    // A single autocommitted update is the lease. A crashed sender cannot block the row forever.
    @Update("""
            UPDATE dispatch_outbox SET claim_token=#{token},
                   available_at=UTC_TIMESTAMP(6)+INTERVAL 30 SECOND
            WHERE id=#{id} AND status=0 AND available_at<=UTC_TIMESTAMP(6) AND failures=#{failures}
            """)
    int claim(@Param("id") long id, @Param("token") String token, @Param("failures") int failures);

    @Update("""
            UPDATE dispatch_outbox SET status=1, published_at=UTC_TIMESTAMP(6),
                available_at=UTC_TIMESTAMP(6), claim_token=NULL, last_error=NULL
            WHERE id=#{id} AND status=0 AND claim_token=#{token}
            """)
    int published(@Param("id") long id, @Param("token") String token);

    @Update("""
            UPDATE dispatch_outbox SET status=IF(failures>=7,2,0), failures=failures+1,
                available_at=TIMESTAMPADD(SECOND,#{seconds},UTC_TIMESTAMP(6)),
                last_error=#{error},claim_token=NULL
            WHERE id=#{id} AND status=0 AND claim_token=#{token}
            """)
    int failed(@Param("id") long id, @Param("token") String token,
               @Param("seconds") int seconds, @Param("error") String error);
}
