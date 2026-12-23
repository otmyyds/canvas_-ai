package com.picturecreate.doccanvas.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.repository.BoardRepository;

/**
 * 画布内容版本递增统一入口。
 * 必须在已持有画布行锁的写事务内调用，通过数据库原子自增后再同步内存实体，
 * 避免并发修改时内存旧 revision 覆盖新值。
 */
@Service
public class BoardRevisionService {

    private final BoardRepository boardRepository;

    public BoardRevisionService(BoardRepository boardRepository) {
        this.boardRepository = boardRepository;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public long bump(Board board) {
        int updated = boardRepository.incrementRevision(board.getId());
        if (updated == 0) {
            throw new IllegalStateException("画布不存在，无法递增版本");
        }
        long revision = boardRepository.findRevisionById(board.getId())
                .orElseThrow(() -> new IllegalStateException("画布不存在，无法读取版本"));
        board.syncRevision(revision);
        return revision;
    }
}
