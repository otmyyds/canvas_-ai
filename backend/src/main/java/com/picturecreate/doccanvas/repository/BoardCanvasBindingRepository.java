package com.picturecreate.doccanvas.repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.picturecreate.doccanvas.domain.BoardCanvasBinding;

public interface BoardCanvasBindingRepository extends JpaRepository<BoardCanvasBinding, UUID> {

    List<BoardCanvasBinding> findByBoardIdOrderByCreatedAtAsc(UUID boardId);

    boolean existsByBoardId(UUID boardId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("delete from BoardCanvasBinding b where b.boardId = :boardId")
    int deleteByBoardId(@Param("boardId") UUID boardId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("delete from BoardCanvasBinding b where b.boardId = :boardId and b.bindingId in :bindingIds")
    int deleteByBoardIdAndBindingIdIn(@Param("boardId") UUID boardId,
            @Param("bindingIds") Collection<String> bindingIds);
}
