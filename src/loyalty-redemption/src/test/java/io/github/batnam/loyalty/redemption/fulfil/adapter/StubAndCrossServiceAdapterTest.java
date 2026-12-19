package io.github.batnam.loyalty.redemption.fulfil.adapter;

import io.github.batnam.loyalty.redemption.fulfil.FulfilmentResult;
import io.github.batnam.loyalty.redemption.fulfil.RewardType;
import io.github.batnam.loyalty.redemption.fulfil.SagaContext;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StubAndCrossServiceAdapterTest {

    private static SagaContext ctx(long sagaId, long rewardId, Map<String, Object> params) {
        return new SagaContext(sagaId, null, 1L, 42L, 99L, "0011223344", rewardId, 5000, params);
    }

    @Test
    void unconfiguredProvidersDoNotProduceSyntheticReceipts() {
        for (var result : java.util.List.of(new MaterialGoodsAdapter().fulfil(ctx(555, 7, Map.of())),
                new CharityDonationAdapter().fulfil(ctx(556, 8, Map.of())))) {
            assertThat(result.isFailure()).isTrue();
            assertThat(result.externalRef()).isNull();
            assertThat(result.detail()).isEqualTo("PROVIDER_UNAVAILABLE");
        }
    }

    @Test
    void tierBoostCarriesGrantToCommitWithoutPostingIt() {
        var result = new TierBoostAdapter().fulfil(ctx(557, 9, Map.of("qualifyingDelta", 2000)));
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.externalRef()).isEqualTo("tierboost-557");
        assertThat(result.qualifyingDelta()).isEqualTo(2000L);
    }

    @Test
    void invalidTierBoostReleasesInsteadOfCharging() {
        var adapter = new TierBoostAdapter();
        assertThat(adapter.fulfil(ctx(558, 10, Map.of())).isFailure()).isTrue();
        for (Object invalid : java.util.List.of(-1, 0, 0.5, "10")) {
            assertThat(adapter.fulfil(ctx(558, 10, Map.of("qualifyingDelta", invalid))).isFailure()).isTrue();
        }
    }

    @Test
    void supportedTypesMatch() {
        assertThat(new MaterialGoodsAdapter().supportedType()).isEqualTo(RewardType.MATERIAL_GOODS);
        assertThat(new CharityDonationAdapter().supportedType()).isEqualTo(RewardType.CHARITY_DONATION);
        assertThat(new TierBoostAdapter().supportedType()).isEqualTo(RewardType.TIER_BOOST);
    }
}
