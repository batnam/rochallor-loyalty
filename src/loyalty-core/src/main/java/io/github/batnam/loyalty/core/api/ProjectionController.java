package io.github.batnam.loyalty.core.api;

import io.github.batnam.loyalty.core.api.dto.MemberDtos.MemberLookupResponse;
import io.github.batnam.loyalty.core.api.dto.MemberDtos.MemberProjectionResponse;
import io.github.batnam.loyalty.core.api.dto.MemberDtos.TierRef;
import io.github.batnam.loyalty.core.domain.member.RedeemableBalance;
import io.github.batnam.loyalty.core.error.CoreException;
import io.github.batnam.loyalty.core.member.Member;
import io.github.batnam.loyalty.core.member.MemberRepository;
import io.github.batnam.loyalty.core.member.MemberStatus;
import io.github.batnam.loyalty.core.program.ProgramConfigService;
import io.github.batnam.loyalty.core.program.QualifyingWindow;
import io.github.batnam.loyalty.core.program.Tier;
import io.github.batnam.loyalty.core.reservation.ReservationRepository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * Projection API (loyalty-core.yaml, tag Projections). Read-side balance + tier projection consulted
 * by {@code loyalty-redemption}'s Eligibility Engine before a reserve, plus the lightweight member
 * lookup {@code loyalty-earning} uses to resolve a customer-scoped EarnEvent to a memberId.
 */
@RestController
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ProjectionController {

    private final MemberRepository members;
    private final ProgramConfigService programConfig;
    private final QualifyingWindow window;
    private final ReservationRepository reservations;
    private final java.time.ZoneId zone;

    public ProjectionController(MemberRepository members, ProgramConfigService programConfig,
                                QualifyingWindow window, ReservationRepository reservations,
                                @org.springframework.beans.factory.annotation.Value("${bank.zone:UTC}") String zone) {
        this.zone = java.time.ZoneId.of(zone);
        this.members = members;
        this.programConfig = programConfig;
        this.window = window;
        this.reservations = reservations;
    }

    @GetMapping("/members/{memberId}/programs/{programId}/projection")
    public MemberProjectionResponse projection(@PathVariable long memberId, @PathVariable long programId) {
        Member m = members.findById(memberId)
                .filter(member -> member.getProgramId().equals(programId))
                .orElseThrow(() -> CoreException.notFound("MEMBER_NOT_FOUND",
                        "member " + memberId + " not enrolled in program " + programId));
        return project(m);
    }

    private MemberProjectionResponse project(Member m) {
        Instant now = Instant.now();
        var program = programConfig.requireProgram(m.getProgramId());
        long qualifying = window.windowedQualifying(m.getMemberId(), m.getProgramId(),
                program.getQualifyingMetric(), m.getQualifyingBalance(), now);
        long effective = RedeemableBalance.effective(m.getRedeemableBalance(),
                reservations.unavailablePoints(m.getMemberId(), now));
        Tier current = null;
        Tier next = null;
        for (Tier t : programConfig.tierLadder(m.getProgramId())) {
            if (qualifying < t.getQualifyingThreshold()) {
                next = t;
                break;
            }
            current = t;
        }
        long floor = current == null ? 0 : current.getQualifyingThreshold();
        float progress = next == null ? 100 : Math.max(0, 100f * (qualifying - floor)
                / Math.max(1, next.getQualifyingThreshold() - floor));
        boolean eligible = m.getStatus() == MemberStatus.ACTIVE && m.getTcsVersionAccepted() != null
                && m.getTcsVersionAccepted() == program.getCurrentTcsVersion();
        return new MemberProjectionResponse(m.getMemberId(), m.getProgramId(), program.getProgramCode(),
                m.getRedeemableBalance(), effective, qualifying, current == null ? null : current.getTierCode(),
                current == null ? null : current.getOrdinal(), m.getStatus(), m.getTcsVersionAccepted(), eligible ? "ELIGIBLE" : "INELIGIBLE",
                tierRef(current), tierRef(next), next == null ? null : next.getQualifyingThreshold() - qualifying,
                progress, now, Math.toIntExact(java.time.temporal.ChronoUnit.DAYS.between(
                        m.getEnrolledAt().atZone(zone).toLocalDate(), now.atZone(zone).toLocalDate())));
    }

    private static TierRef tierRef(Tier tier) {
        return tier == null ? null : new TierRef(tier.getTierId(), tier.getTierCode());
    }

    public record Enrollment(long programId, String programCode, MemberStatus optInStatus,
                             Integer tcsVersionAccepted, String eligibilityStatus,
                             long redeemableBalance, long qualifyingBalance, TierRef tier) {}

    @GetMapping("/members/programs")
    public List<Enrollment> programs(@RequestParam long customerId) {
        return members.findByCustomerId(customerId).stream().map(this::project)
                .map(p -> new Enrollment(p.programId(), p.programCode(), p.status(), p.tcsVersionAccepted(),
                        p.eligibilityStatus(), p.redeemableBalance(), p.qualifyingBalance(), p.tier())).toList();
    }

    public record Summary(long memberId, long customerId, Instant createdAt) {}
    public record Detail(long memberId, long customerId, Instant createdAt, List<MemberProjectionResponse> programs) {}

    @GetMapping("/members")
    public List<Summary> find(@RequestParam long customerId) {
        return members.findByCustomerId(customerId).stream()
                .map(m -> new Summary(m.getMemberId(), customerId, m.getEnrolledAt())).toList();
    }

    @GetMapping("/members/{memberId}")
    public Detail detail(@PathVariable long memberId) {
        Member m = members.findById(memberId)
                .orElseThrow(() -> CoreException.notFound("MEMBER_NOT_FOUND", "unknown member"));
        return new Detail(memberId, m.getCustomerId(), m.getEnrolledAt(), List.of(project(m)));
    }

    @GetMapping("/members/earn-targets")
    public List<MemberLookupResponse> earnTargets(@RequestParam long customerId, @RequestParam Instant occurredAt) {
        if (!members.historyGaps(customerId, occurredAt).isEmpty()) {
            throw CoreException.conflict("MEMBERSHIP_HISTORY_UNKNOWN", "membership state predates recorded history");
        }
        return members.activeAt(customerId, occurredAt).stream().map(m ->
                new MemberLookupResponse(m.getMemberId(), m.getProgramId(), MemberStatus.ACTIVE,
                        programConfig.earnMultiplierFor(m.getProgramId(), m.getTierCode()), m.getTierCode(), m.getActiveSince())).toList();
    }

    public record ScopedTarget(long memberId, long programId, String status,
                               java.math.BigDecimal earnMultiplier, String tierCode, Instant activeSince) {}

    @GetMapping(value = "/members/earn-targets", params = "includeGaps=true")
    public List<ScopedTarget> scopedTargets(@RequestParam long customerId, @RequestParam Instant occurredAt) {
        var targets = new java.util.TreeMap<Long, ScopedTarget>();
        for (var m : members.activeAt(customerId, occurredAt)) {
            targets.put(m.getProgramId(), new ScopedTarget(m.getMemberId(), m.getProgramId(), "ACTIVE",
                    programConfig.earnMultiplierFor(m.getProgramId(), m.getTierCode()), m.getTierCode(), m.getActiveSince()));
        }
        for (var m : members.historyGaps(customerId, occurredAt))
            targets.put(m.getProgramId(), new ScopedTarget(m.getMemberId(), m.getProgramId(), "HISTORY_UNKNOWN", null, null, null));
        return List.copyOf(targets.values());
    }

    public record EnrollmentWindow(String prior, MemberLookupResponse member) {}

    @GetMapping("/members/enrollment")
    public EnrollmentWindow enrollment(@RequestParam long customerId, @RequestParam long programId,
                                 @RequestParam Instant occurredAt) {
        var observation = members.enrollment(customerId, programId, occurredAt);
        if (observation.isEmpty()) return new EnrollmentWindow("UNAVAILABLE", null);
        var row = observation.get();
        if (row.getJoinedAt() == null || !List.of("FIRST", "OPTED_OUT").contains(row.getPrior()))
            return new EnrollmentWindow(row.getPrior(), null);
        return new EnrollmentWindow(row.getPrior(), new MemberLookupResponse(row.getMemberId(), programId,
                MemberStatus.ACTIVE, programConfig.earnMultiplierFor(programId, row.getTierCode()),
                row.getTierCode(), row.getJoinedAt()));
    }

    @GetMapping("/members/lookup")
    public MemberLookupResponse lookup(@RequestParam long programId, @RequestParam long customerId) {
        Member m = members.findByProgramIdAndCustomerId(programId, customerId)
                .orElseThrow(() -> CoreException.notFound("MEMBER_NOT_FOUND",
                        "no member for program " + programId + " customer " + customerId));
        return MemberLookupResponse.from(m,
                programConfig.earnMultiplierFor(m.getProgramId(), m.getCurrentTierCode()));
    }
}
