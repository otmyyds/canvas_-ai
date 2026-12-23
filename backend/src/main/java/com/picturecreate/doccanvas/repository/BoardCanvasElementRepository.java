package com.picturecreate.doccanvas.repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.picturecreate.doccanvas.domain.BoardCanvasElement;

public interface BoardCanvasElementRepository extends JpaRepository<BoardCanvasElement, UUID> {

    List<BoardCanvasElement> findByBoardIdOrderByCreatedAtAsc(UUID boardId);

    boolean existsByBoardId(UUID boardId);

    /** 视口查询自由元素：缺少坐标的历史元素保守返回 */
    @Query("""
            select e from BoardCanvasElement e
            where e.boardId = :boardId
              and (e.x is null or (e.x between :minX and :maxX))
              and (e.y is null or (e.y between :minY and :maxY))
            order by e.createdAt asc
            """)
    List<BoardCanvasElement> findByBoardIdInViewport(@Param("boardId") UUID boardId,
            @Param("minX") double minX, @Param("minY") double minY,
            @Param("maxX") double maxX, @Param("maxY") double maxY);

    Optional<BoardCanvasElement> findByBoardIdAndElementId(UUID boardId, String elementId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("delete from BoardCanvasElement e where e.boardId = :boardId")
    int deleteByBoardId(@Param("boardId") UUID boardId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("delete from BoardCanvasElement e where e.boardId = :boardId and e.elementId in :elementIds")
    int deleteByBoardIdAndElementIdIn(@Param("boardId") UUID boardId,
            @Param("elementIds") Collection<String> elementIds);
}
