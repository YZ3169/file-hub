package com.yuzhuo.filehub.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuo.filehub.rag.entity.RagOutboxEvent;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface RagOutboxEventMapper extends BaseMapper<RagOutboxEvent> {

    @Select("SELECT * FROM rag_outbox_event WHERE delivery_status = 'PENDING' "
            + "AND next_retry_at <= #{now} ORDER BY id ASC LIMIT #{limit}")
    List<RagOutboxEvent> findDuePending(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("<script>SELECT * FROM rag_outbox_event "
            + "WHERE delivery_status IN ('PENDING', 'FAILED') "
            + "AND event_type IN ('BINDING_REMOVE', 'KB_DELETED') "
            + "AND kb_id IN <foreach collection='kbIds' item='id' open='(' separator=',' close=')'>#{id}</foreach> "
            + "ORDER BY id ASC LIMIT #{limit}</script>")
    List<RagOutboxEvent> findPendingRemovalsByKbIds(@Param("kbIds") List<String> kbIds, @Param("limit") int limit);

    @Select("SELECT * FROM rag_outbox_event WHERE id > #{afterId} ORDER BY id ASC LIMIT #{limit}")
    List<RagOutboxEvent> findAfterId(@Param("afterId") long afterId, @Param("limit") int limit);

    @Update("<script>UPDATE rag_outbox_event SET delivery_status = 'SENT', sent_at = #{sentAt} "
            + "WHERE delivery_status = 'PENDING' AND id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>")
    int markSentBatch(@Param("ids") List<Long> ids, @Param("sentAt") LocalDateTime sentAt);

    @Update("<script>UPDATE rag_outbox_event SET delivery_status = 'SENT', sent_at = #{sentAt} "
            + "WHERE delivery_status IN ('PENDING', 'FAILED') AND id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>")
    int markSentByIds(@Param("ids") List<Long> ids, @Param("sentAt") LocalDateTime sentAt);

    @Delete("DELETE FROM rag_outbox_event WHERE delivery_status = 'SENT' AND sent_at < #{cutoff}")
    int deleteSentBefore(@Param("cutoff") LocalDateTime cutoff);
}
