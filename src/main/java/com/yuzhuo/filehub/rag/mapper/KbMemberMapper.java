package com.yuzhuo.filehub.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuo.filehub.rag.entity.KbMember;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface KbMemberMapper extends BaseMapper<KbMember> {

    @Select("SELECT * FROM kb_member WHERE kb_id = #{kbId} AND user_id = #{userId} LIMIT 1")
    KbMember findByKbAndUser(@Param("kbId") String kbId, @Param("userId") Long userId);

    @Select("SELECT * FROM kb_member WHERE kb_id = #{kbId} ORDER BY id ASC")
    List<KbMember> listByKbId(@Param("kbId") String kbId);

    @Select("SELECT kb_id FROM kb_member WHERE user_id = #{userId}")
    List<String> listKbIdsByUserId(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM kb_member WHERE kb_id = #{kbId} AND role = 'ADMIN'")
    int countAdmins(@Param("kbId") String kbId);

    @Delete("DELETE FROM kb_member WHERE kb_id = #{kbId}")
    int deleteByKbId(@Param("kbId") String kbId);

    @Delete("DELETE FROM kb_member WHERE kb_id = #{kbId} AND user_id = #{userId}")
    int deleteByKbAndUser(@Param("kbId") String kbId, @Param("userId") Long userId);
}
