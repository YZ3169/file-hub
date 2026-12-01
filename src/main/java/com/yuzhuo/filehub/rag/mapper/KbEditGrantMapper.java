package com.yuzhuo.filehub.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuo.filehub.rag.entity.KbEditGrant;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface KbEditGrantMapper extends BaseMapper<KbEditGrant> {

    @Select("SELECT * FROM kb_edit_grant WHERE kb_id = #{kbId} AND file_id = #{fileId} "
            + "AND grantee_user_id = #{userId} AND status = 'APPROVED' ORDER BY id DESC")
    List<KbEditGrant> findApprovedForUser(@Param("kbId") String kbId,
                                          @Param("fileId") String fileId,
                                          @Param("userId") Long userId);

    @Select("SELECT * FROM kb_edit_grant WHERE kb_id = #{kbId} AND file_id = #{fileId} "
            + "AND grantee_user_id = #{userId} AND status = 'PENDING' LIMIT 1")
    KbEditGrant findPendingForUser(@Param("kbId") String kbId,
                                   @Param("fileId") String fileId,
                                   @Param("userId") Long userId);

    @Select("SELECT * FROM kb_edit_grant WHERE owner_id = #{ownerId} AND status = 'PENDING' ORDER BY id DESC")
    List<KbEditGrant> listPendingByOwner(@Param("ownerId") Long ownerId);

    @Select("SELECT COUNT(*) FROM kb_edit_grant WHERE owner_id = #{ownerId} AND status = 'PENDING'")
    long countPendingByOwner(@Param("ownerId") Long ownerId);

    @Select("SELECT * FROM kb_edit_grant WHERE kb_id = #{kbId} AND file_id = #{fileId} ORDER BY id DESC")
    List<KbEditGrant> listByKbAndFile(@Param("kbId") String kbId, @Param("fileId") String fileId);

    @Select("SELECT * FROM kb_edit_grant WHERE kb_id = #{kbId} AND grantee_user_id = #{userId} "
            + "AND status IN ('APPROVED', 'PENDING')")
    List<KbEditGrant> listActiveOrPendingByKbAndGrantee(@Param("kbId") String kbId,
                                                        @Param("userId") Long userId);

    @Delete("DELETE FROM kb_edit_grant WHERE kb_id = #{kbId}")
    int deleteByKbId(@Param("kbId") String kbId);

    @Delete("DELETE FROM kb_edit_grant WHERE file_id = #{fileId}")
    int deleteByFileId(@Param("fileId") String fileId);

    @Delete("DELETE FROM kb_edit_grant WHERE kb_id = #{kbId} AND file_id = #{fileId}")
    int deleteByKbAndFile(@Param("kbId") String kbId, @Param("fileId") String fileId);

    @Delete("DELETE FROM kb_edit_grant WHERE kb_id = #{kbId} AND grantee_user_id = #{userId}")
    int deleteByKbAndGrantee(@Param("kbId") String kbId, @Param("userId") Long userId);
}
