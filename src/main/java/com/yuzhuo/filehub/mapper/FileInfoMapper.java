package com.yuzhuo.filehub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuo.filehub.entity.FileInfo;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface FileInfoMapper extends BaseMapper<FileInfo> {

    @Select("SELECT * FROM file_info WHERE file_id = #{fileId} AND status = 1 FOR UPDATE")
    FileInfo lockDoneByFileId(@Param("fileId") String fileId);

    /**
     * 秒传查询：同 hash + 同大小且已完成的文件才算命中。
     *
     * <p>返回多条而不是一条：正常情况下同一内容只有一份物理文件，但历史上可能留下
     * 多条指向不同 storage_path 的记录（早期去重漏洞/手工操作）。调用方逐条检查
     * 物理文件是否真的存在，避免命中的是一条「库里有、盘上没有」的坏记录。</p>
     */
    @Select("SELECT * FROM file_info WHERE file_hash = #{hash} AND file_size = #{size} "
            + "AND status = 1 ORDER BY id LIMIT 50")
    List<FileInfo> findDoneListByHashAndSize(@Param("hash") String hash, @Param("size") long size);

    /**
     * 秒传预检按所有者过滤：普通用户绝不能通过 check 拿到别人的 fileId。
     * 管理员额外包含 owner_id IS NULL 的历史数据。
     */
    @Select("<script>SELECT * FROM file_info WHERE file_hash = #{hash} AND file_size = #{size} "
            + "AND status = 1 AND (owner_id = #{ownerId}"
            + "<if test='includeLegacy'> OR owner_id IS NULL</if>) "
            + "ORDER BY id LIMIT 50</script>")
    List<FileInfo> findDoneListByOwnerAndHashAndSize(@Param("hash") String hash,
                                                     @Param("size") long size,
                                                     @Param("ownerId") Long ownerId,
                                                     @Param("includeLegacy") boolean includeLegacy);

    /**
     * 数一下还有几行逻辑文件引用同一个物理文件——秒传会让多行共享一个 storage_path，
     * 只有引用数为 1 时才能真删磁盘文件。回收站（status = 2）仍保留物理引用以便恢复。
     */
    @Select("SELECT COUNT(*) FROM file_info WHERE storage_path = #{path} AND status IN (1, 2)")
    int countByStoragePath(String path);

    /**
     * 合并完成的落库动作。带上 status = 0 条件，天然幂等：
     * 两个请求同时点「完成」时，只有一个能把 0 改成 1，另一个影响 0 行、直接跳过后续清理。
     */
    @Update("UPDATE file_info SET storage_path = #{path}, status = 1, update_time = NOW() "
            + "WHERE file_id = #{fileId} AND status = 0")
    int markDone(String fileId, String path);

    /**
     * 每上传成功一个分片就刷新一次 update_time。
     * 清理任务靠它区分「用户慢慢传」和「项目已废弃」——不能拿 create_time 当判据。
     */
    @Update("UPDATE file_info SET update_time = NOW() WHERE file_id = #{fileId} AND status = 0")
    int touchUploading(String fileId);

    /**
     * 长时间没有任何分片落盘的上传任务，交给定时任务回收。
     * 截止时间由 Java 算好传入：DATE_SUB 是 MySQL 方言，桌面版 H2 没有；
     * 直接比较列和参数也更容易命中 idx_status_update。
     */
    @Select("SELECT * FROM file_info WHERE status = 0 "
            + "AND update_time < #{cutoff} "
            + "ORDER BY id LIMIT 200")
    List<FileInfo> findExpiredUploading(@Param("cutoff") LocalDateTime cutoff);

    /**
     * 清理时的条件删除：从「查到过期」到「拿锁后删除」之间，分片可能刚刷新过 update_time。
     * 只有仍然是上传中、且仍然过期的行才删；返回 0 表示任务已复活或已被处理。
     */
    @Update("DELETE FROM file_info WHERE id = #{id} AND status = 0 "
            + "AND update_time < #{cutoff}")
    int deleteExpiredById(@Param("id") Long id, @Param("cutoff") LocalDateTime cutoff);

    /** 仍在进行中的任务 id，用于判断 chunks/ 下哪些目录是孤儿 */
    @Select("SELECT file_id FROM file_info WHERE status = 0")
    List<String> findUploadingFileIds();

    /** 所有被引用的物理文件路径，用于判断 files/ 下哪些成品是孤儿（含回收站） */
    @Select("SELECT DISTINCT storage_path FROM file_info "
            + "WHERE status IN (1, 2) AND storage_path IS NOT NULL")
    List<String> findAllStoragePaths();

    /** 回收站：到期自动彻底清理 */
    @Select("SELECT * FROM file_info WHERE status = 2 AND deleted_at < #{cutoff} ORDER BY id LIMIT 200")
    List<FileInfo> findExpiredTrash(@Param("cutoff") LocalDateTime cutoff);

    @Update("DELETE FROM file_info WHERE id = #{id} AND status = 2 AND deleted_at < #{cutoff}")
    int deleteExpiredTrashById(@Param("id") Long id, @Param("cutoff") LocalDateTime cutoff);

    /** 清空回收站：只删仍在回收站中的行；期间被恢复（status 已变）的返回 0、原样保留 */
    @Update("DELETE FROM file_info WHERE id = #{id} AND status = 2")
    int deleteTrashById(@Param("id") Long id);

    /**
     * 流式覆盖替换：在同一事务内按所有者与精确路径条件删除旧的已完成行。
     * 必须按字节比较：MySQL 默认 utf8mb4_general_ci 下 '=' 不区分大小写，
     * 另一请求把 Report.txt 改名为 report.txt 后仍会被误删；
     * MySQL 用 CAST(... AS BINARY)（等价变长字节），H2 用 CAST(... AS VARBINARY)（避免 BINARY(1) 截断）。
     */
    @Delete("<script>DELETE FROM file_info WHERE id = #{id} AND owner_id = #{ownerId} AND status = 1 "
            + "<choose>"
            + "  <when test=\"_databaseId == 'h2'\">"
            + "    AND CAST(file_name AS VARBINARY) = CAST(#{fileName} AS VARBINARY)"
            + "    AND CAST(relative_path AS VARBINARY) = CAST(#{relativePath} AS VARBINARY)"
            + "  </when>"
            + "  <otherwise>"
            + "    AND CAST(file_name AS BINARY) = CAST(#{fileName} AS BINARY)"
            + "    AND CAST(relative_path AS BINARY) = CAST(#{relativePath} AS BINARY)"
            + "  </otherwise>"
            + "</choose></script>")
    int deleteDoneByIdAndPath(@Param("id") Long id,
                              @Param("ownerId") Long ownerId,
                              @Param("fileName") String fileName,
                              @Param("relativePath") String relativePath);

    @Update("UPDATE file_info SET status = 2, deleted_at = #{now}, update_time = #{now} "
            + "WHERE id = #{id} AND status = 1")
    int moveToTrash(@Param("id") Long id, @Param("now") LocalDateTime now);

    @Update("UPDATE file_info SET status = 1, deleted_at = NULL, update_time = #{now} "
            + "WHERE id = #{id} AND status = 2")
    int restoreFromTrash(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 原地内容覆盖条件更新：仅当记录仍为已完成态且（若指定）哈希匹配乐观锁时更新 */
    @Update("<script>UPDATE file_info SET file_size = #{fileSize}, file_hash = #{fileHash}, "
            + "chunk_size = #{chunkSize}, chunk_total = #{chunkTotal}, "
            + "storage_path = #{storagePath}, update_time = #{now} "
            + "WHERE id = #{id} AND status = 1"
            + "<if test='expectedFileHash != null and expectedFileHash != \"\"'> "
            + "AND file_hash = #{expectedFileHash}</if></script>")
    int updateInPlaceContent(@Param("id") Long id,
                             @Param("fileSize") long fileSize,
                             @Param("fileHash") String fileHash,
                             @Param("chunkSize") int chunkSize,
                             @Param("chunkTotal") int chunkTotal,
                             @Param("storagePath") String storagePath,
                             @Param("now") LocalDateTime now,
                             @Param("expectedFileHash") String expectedFileHash);

    /** 配额统计：包含上传中、已完成及回收站占用，防止并发上传或删后传绕过配额 */
    @Select("SELECT COALESCE(SUM(file_size), 0) FROM file_info "
            + "WHERE owner_id = #{ownerId} AND status IN (0, 1, 2)")
    long sumQuotaUsedByOwner(@Param("ownerId") Long ownerId);

    /** 列出某个用户的全部已完成文件，供目录视图及 WebDAV 使用 */
    @Select("<script>SELECT * FROM file_info WHERE status = 1 AND (owner_id = #{ownerId}"
            + "<if test='includeLegacy'> OR owner_id IS NULL</if>) ORDER BY id DESC</script>")
    List<FileInfo> listDoneByOwner(@Param("ownerId") Long ownerId,
                                   @Param("includeLegacy") boolean includeLegacy);

    @Select("SELECT COUNT(*) FROM file_info WHERE status = 1")
    long countDone();

    @Select("SELECT COUNT(*) FROM file_info WHERE status = 0")
    long countUploading();

    /** 逻辑字节数：每个逻辑文件都算一遍 */
    @Select("SELECT COALESCE(SUM(file_size), 0) FROM file_info WHERE status = 1")
    long sumLogicalBytes();

    /** 物理字节数：按 storage_path 去重，秒传共享的物理文件只算一次 */
    @Select("SELECT COALESCE(SUM(sz), 0) FROM ("
            + "  SELECT MAX(file_size) AS sz FROM file_info WHERE status = 1 GROUP BY storage_path"
            + ") t")
    long sumPhysicalBytes();

    // ---- 按所有者统计（管理员默认包含 owner_id IS NULL 的历史数据） ----

    @Select("<script>SELECT COUNT(*) FROM file_info WHERE status = 1 AND (owner_id = #{ownerId}"
            + "<if test='includeLegacy'> OR owner_id IS NULL</if>)</script>")
    long countDoneByOwner(@Param("ownerId") Long ownerId,
                          @Param("includeLegacy") boolean includeLegacy);

    @Select("<script>SELECT COUNT(*) FROM file_info WHERE status = 0 AND (owner_id = #{ownerId}"
            + "<if test='includeLegacy'> OR owner_id IS NULL</if>)</script>")
    long countUploadingByOwner(@Param("ownerId") Long ownerId,
                               @Param("includeLegacy") boolean includeLegacy);

    @Select("<script>SELECT COALESCE(SUM(file_size), 0) FROM file_info WHERE status = 1 "
            + "AND (owner_id = #{ownerId}"
            + "<if test='includeLegacy'> OR owner_id IS NULL</if>)</script>")
    long sumLogicalBytesByOwner(@Param("ownerId") Long ownerId,
                                @Param("includeLegacy") boolean includeLegacy);

    /**
     * 物理字节数按 storage_path 去重。用户能看到两条指向同一物理文件的记录时只计一次；
     * 这不等于全局去重收益——别的用户独占的物理文件不会出现在这里。
     */
    @Select("<script>SELECT COALESCE(SUM(sz), 0) FROM ("
            + "  SELECT MAX(file_size) AS sz FROM file_info WHERE status = 1 "
            + "  AND (owner_id = #{ownerId}"
            + "<if test='includeLegacy'> OR owner_id IS NULL</if>) "
            + "  GROUP BY storage_path"
            + ") t</script>")
    long sumPhysicalBytesByOwner(@Param("ownerId") Long ownerId,
                                 @Param("includeLegacy") boolean includeLegacy);
}
