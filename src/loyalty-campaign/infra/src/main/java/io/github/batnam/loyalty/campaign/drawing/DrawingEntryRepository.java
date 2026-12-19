package io.github.batnam.loyalty.campaign.drawing;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Entry recording (L3 §3.2) is a single window-gated conditional INSERT — the {@code SELECT … WHERE
 * status=OPEN AND now() BETWEEN window} predicate eliminates the SELECT-then-INSERT race, and
 * {@code ON CONFLICT (idempotency_key) DO NOTHING} makes a Saga replay a cheap no-op. 0 rows affected
 * means either "outside window / closed" or "duplicate key"; the service disambiguates by looking the
 * key up.
 */
public interface DrawingEntryRepository extends JpaRepository<DrawingEntry, Long> {

    @Modifying
    @Query(value = """
            INSERT INTO drawing_entry (drawing_id, member_id, saga_id, idempotency_key, weight)
            SELECT :drawingId, :memberId, :sagaId, :idempotencyKey, :weight
            WHERE EXISTS (
                SELECT 1 FROM drawing
                WHERE drawing_id = :drawingId AND status = 'OPEN'
                  AND now() BETWEEN entry_window_start AND entry_window_end)
            ON CONFLICT (idempotency_key) DO NOTHING
            """, nativeQuery = true)
    int insertIfWindowOpen(@Param("drawingId") long drawingId,
                           @Param("memberId") long memberId,
                           @Param("sagaId") Long sagaId,
                           @Param("idempotencyKey") String idempotencyKey,
                           @Param("weight") int weight);

    Optional<DrawingEntry> findByIdempotencyKey(String idempotencyKey);

    /** Immutable entry order (by entry_id) the Winner Selection reads. */
    List<DrawingEntry> findByDrawingIdOrderByEntryIdAsc(long drawingId);

    interface MemberEntry {
        Long getDrawingId();
        Long getCampaignId();
        Long getEntryId();
        Boolean getIsWinner();
        Instant getDrawnAt();
    }

    // Winner indices are zero-based across the whole drawing, including other members' entries.
    @Query(value = """
            WITH ranked AS (
                SELECT d.campaign_id, e.drawing_id, e.entry_id, e.member_id,
                       row_number() OVER (PARTITION BY e.drawing_id ORDER BY e.entry_id) - 1 AS position
                FROM drawing_entry e JOIN drawing d ON d.drawing_id = e.drawing_id
                WHERE d.program_id = :programId
                  AND EXISTS (SELECT 1 FROM drawing_entry mine
                              WHERE mine.drawing_id = d.drawing_id AND mine.member_id = :memberId)
            )
            SELECT r.drawing_id AS "drawingId", r.campaign_id AS "campaignId", r.entry_id AS "entryId",
                   w.winner_id IS NOT NULL AS "isWinner", w.drawn_at AS "drawnAt"
            FROM ranked r LEFT JOIN winner_record w
              ON w.drawing_id = r.drawing_id AND w.winner_index = r.position
            WHERE r.member_id = :memberId ORDER BY r.entry_id DESC
            """, nativeQuery = true)
    List<MemberEntry> listByMember(@Param("memberId") long memberId, @Param("programId") long programId);

    long countByDrawingIdAndMemberId(long drawingId, long memberId);

    long countByDrawingId(long drawingId);
}
