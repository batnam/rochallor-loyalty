-- A hold fixes its FIFO sources without consuming them. Adjusted credits have no cohort.
CREATE TABLE reservation_cohort (
    reservation_id BIGINT NOT NULL REFERENCES point_reservation(reservation_id),
    cohort_id BIGINT NOT NULL REFERENCES point_cohort(cohort_id),
    points BIGINT NOT NULL CHECK (points > 0),
    PRIMARY KEY (reservation_id, cohort_id)
);
CREATE INDEX active_member_reservations ON point_reservation(member_id)
    WHERE status IN ('HELD', 'RECONCILING');
CREATE INDEX open_member_cohorts ON point_cohort(member_id, earned_at, cohort_id)
    WHERE original_amount > consumed_amount + expired_amount;

CREATE FUNCTION active_holds(p_member bigint, p_at timestamptz)
RETURNS TABLE(reservation_id bigint, points bigint) LANGUAGE sql STABLE AS $$
    SELECT r.reservation_id, r.points FROM point_reservation r
    WHERE r.member_id = p_member AND
          (r.status = 'RECONCILING' OR (r.status = 'HELD' AND r.held_until > p_at))
$$;

-- Refunds can reduce the remaining backing below the original hold. Never transfer the
-- shortfall to another cohort. The full commitment still counts against the balance.
CREATE FUNCTION free_cohorts(p_member bigint, p_at timestamptz)
RETURNS TABLE(cohort_id bigint, entry_id bigint, earned_at timestamptz, expires_at timestamptz, free bigint)
LANGUAGE sql STABLE AS $$
    SELECT c.cohort_id, c.entry_id, c.earned_at,
           coalesce(greatest(d.proposed, d.effective_at), c.expires_at),
           greatest(0, c.original_amount - c.consumed_amount - c.expired_amount - coalesce(h.points, 0))::bigint
    FROM point_cohort c
    LEFT JOIN (
        SELECT a.cohort_id, sum(a.points) AS points
        FROM active_holds(p_member, p_at) r JOIN reservation_cohort a USING (reservation_id)
        GROUP BY a.cohort_id
    ) h USING (cohort_id)
    LEFT JOIN expiry_conversion d ON d.cohort_id = c.cohort_id AND d.original = c.expires_at
        AND d.approved_at IS NOT NULL AND d.applied_at IS NULL AND d.effective_at <= p_at
    WHERE c.member_id = p_member AND c.original_amount > c.consumed_amount + c.expired_amount
$$;

CREATE FUNCTION fifo_allocation(p_member bigint, p_points bigint, p_at timestamptz,
                                posted_before timestamptz DEFAULT NULL)
RETURNS TABLE(cohort_id bigint, points bigint) LANGUAGE sql STABLE AS $$
    SELECT c.cohort_id, least(c.free, p_points - c.prior_points)::bigint
    FROM (
        SELECT f.cohort_id, f.free, coalesce(sum(f.free) OVER (
            ORDER BY f.earned_at, f.cohort_id ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0) AS prior_points
        FROM free_cohorts(p_member, p_at) f
        WHERE f.free > 0 AND f.expires_at > p_at
          AND (posted_before IS NULL OR EXISTS (
              SELECT 1 FROM point_ledger l WHERE l.entry_id = f.entry_id AND l.created_at <= posted_before))
    ) c WHERE c.prior_points < p_points
$$;

-- Earlier versions did not record allocations. Reconstruct only still-open obligations,
-- in insertion order, from what remains of credits already posted when the hold began.
DO $$
DECLARE
    h record;
BEGIN
    FOR h IN SELECT * FROM point_reservation
             WHERE status = 'RECONCILING' OR (status = 'HELD' AND held_until > now())
             ORDER BY reservation_id
    LOOP
        INSERT INTO reservation_cohort
        SELECT h.reservation_id, f.cohort_id, f.points
        FROM fifo_allocation(h.member_id, h.points, h.created_at, h.created_at) f;
    END LOOP;
END $$;
