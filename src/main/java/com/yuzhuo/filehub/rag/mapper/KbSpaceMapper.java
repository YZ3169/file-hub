package com.yuzhuo.filehub.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuo.filehub.rag.entity.KbSpace;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface KbSpaceMapper extends BaseMapper<KbSpace> {

    @Select("SELECT * FROM kb_space WHERE kb_id = #{kbId} LIMIT 1")
    KbSpace findByKbId(@Param("kbId") String kbId);

    @Select("SELECT * FROM kb_space WHERE kb_id = #{kbId} FOR UPDATE")
    KbSpace lockByKbId(@Param("kbId") String kbId);

    @Select("<script>SELECT * FROM kb_space WHERE kb_id IN "
            + "<foreach collection='kbIds' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>")
    List<KbSpace> listByKbIds(@Param("kbIds") java.util.Collection<String> kbIds);

    @Select("SELECT s.* FROM kb_space s INNER JOIN kb_member m ON s.kb_id = m.kb_id "
            + "WHERE m.user_id = #{userId} ORDER BY s.space_type ASC, s.id ASC")
    List<KbSpace> listByMemberUserId(@Param("userId") Long userId);

    @Select("SELECT * FROM kb_space WHERE owner_id = #{ownerId} AND space_type = 'PERSONAL' ORDER BY id ASC LIMIT 1")
    KbSpace findPersonalByOwner(@Param("ownerId") Long ownerId);

    @Select("SELECT s.* FROM kb_space s INNER JOIN kb_member m "
            + "ON s.kb_id = m.kb_id AND m.user_id = s.owner_id "
            + "WHERE s.owner_id = #{ownerId} AND s.auto_folders IS NOT NULL "
            + "AND m.role = 'ADMIN'")
    List<KbSpace> listWithAutoFoldersByOwner(@Param("ownerId") Long ownerId);
}
