package com.yuzhuo.filehub.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuo.filehub.rag.entity.RagMessage;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface RagMessageMapper extends BaseMapper<RagMessage> {

    @Select("SELECT * FROM rag_message WHERE session_id = #{sessionId} ORDER BY id ASC")
    List<RagMessage> listBySessionId(@Param("sessionId") String sessionId);

    @Select("SELECT id, session_id, role, content, create_time FROM rag_message "
            + "WHERE session_id = #{sessionId} ORDER BY id DESC LIMIT #{limit}")
    List<RagMessage> listRecentBySessionId(@Param("sessionId") String sessionId, @Param("limit") int limit);

    @Delete("DELETE FROM rag_message WHERE session_id = #{sessionId}")
    int deleteBySessionId(@Param("sessionId") String sessionId);
}
