package com.yuzhuo.filehub.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuo.filehub.rag.entity.RagSession;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface RagSessionMapper extends BaseMapper<RagSession> {

    @Select("SELECT * FROM rag_session WHERE session_id = #{sessionId} LIMIT 1")
    RagSession findBySessionId(@Param("sessionId") String sessionId);

    @Select("SELECT * FROM rag_session WHERE user_id = #{userId} ORDER BY update_time DESC, id DESC")
    List<RagSession> listByUserId(@Param("userId") Long userId);

    @Delete("DELETE FROM rag_session WHERE session_id = #{sessionId} AND user_id = #{userId}")
    int deleteBySessionAndUser(@Param("sessionId") String sessionId, @Param("userId") Long userId);
}
