package com.yuzhuo.filehub.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuo.filehub.rag.entity.KbFileBinding;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface KbFileBindingMapper extends BaseMapper<KbFileBinding> {

    @Select("SELECT * FROM kb_file_binding WHERE kb_id = #{kbId} AND file_id = #{fileId} LIMIT 1")
    KbFileBinding findByKbAndFile(@Param("kbId") String kbId, @Param("fileId") String fileId);

    @Select("SELECT * FROM kb_file_binding WHERE file_id = #{fileId}")
    List<KbFileBinding> listByFileId(@Param("fileId") String fileId);

    @Select("SELECT COUNT(1) FROM kb_file_binding WHERE file_id = #{fileId} AND active = 1")
    long countActiveByFileId(@Param("fileId") String fileId);

    default boolean existsActiveByFileId(String fileId) {
        return countActiveByFileId(fileId) > 0;
    }

    @Select("SELECT * FROM kb_file_binding WHERE kb_id = #{kbId} AND owner_id = #{ownerId}")
    List<KbFileBinding> listByKbAndOwner(@Param("kbId") String kbId, @Param("ownerId") Long ownerId);

    @Select("<script>SELECT * FROM kb_file_binding WHERE active = 1 AND file_id IN "
            + "<foreach collection='fileIds' item='fid' open='(' separator=',' close=')'>#{fid}</foreach></script>")
    List<KbFileBinding> listActiveByFileIds(@Param("fileIds") java.util.Collection<String> fileIds);

    @Select("SELECT * FROM kb_file_binding WHERE kb_id = #{kbId} AND active = 1 ORDER BY id DESC")
    List<KbFileBinding> listActiveByKbId(@Param("kbId") String kbId);

    @Select("SELECT COUNT(*) FROM kb_file_binding WHERE kb_id = #{kbId} AND active = 1")
    long countActiveByKbId(@Param("kbId") String kbId);

    @Select("SELECT COUNT(*) FROM kb_file_binding WHERE kb_id = #{kbId} AND active = 1 "
            + "AND index_status IN ('READY', 'FTS_ONLY')")
    long countSearchableByKbId(@Param("kbId") String kbId);

    @Update("UPDATE kb_file_binding SET index_status = #{status}, chunk_count = #{chunkCount}, "
            + "error_message = #{errorMessage}, indexed_at = #{indexedAt}, update_time = #{now} "
            + "WHERE kb_id = #{kbId} AND file_id = #{fileId} AND file_hash = #{fileHash} AND active = 1")
    int updateIndexStatus(@Param("kbId") String kbId,
                          @Param("fileId") String fileId,
                          @Param("fileHash") String fileHash,
                          @Param("status") String status,
                          @Param("chunkCount") int chunkCount,
                          @Param("errorMessage") String errorMessage,
                          @Param("indexedAt") LocalDateTime indexedAt,
                          @Param("now") LocalDateTime now);

    @Delete("DELETE FROM kb_file_binding WHERE kb_id = #{kbId}")
    int deleteByKbId(@Param("kbId") String kbId);

    @Delete("DELETE FROM kb_file_binding WHERE file_id = #{fileId}")
    int deleteByFileId(@Param("fileId") String fileId);
}
