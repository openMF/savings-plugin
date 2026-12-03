package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

class TellerAmlGuardTest {

  private final TellerAmlScreeningService screening = mock(TellerAmlScreeningService.class);
  private final TellerAmlTransactionGuard guard = new TellerAmlTransactionGuard(screening);
  private final AppUser actor = mock(AppUser.class);

  @ParameterizedTest
  @EnumSource(Decision.class)
  void everyDecisionHoldsNewPostingUntilNativeGuardExists(Decision decision) {
    ReflectionTestUtils.setField(guard, "mode", TellerAmlTransactionGuard.Mode.HOLD);
    for (var operation : Operation.values()) {
      for (var method : Method.values()) {
        var transaction = TellerAmlDecisionServiceTest.tx(operation, method, "300000.01", "MXN");
        var status = new Status("correlation", decision, "test", "test", null, null, true);
        when(screening.screen(transaction, "native-key", actor, "EXECUTION_HELD", "digest"))
            .thenReturn(status);
        var exception =
            assertThrows(
                GeneralPlatformDomainRuleException.class,
                () -> guard.beforePosting(transaction, "native-key", actor, "digest"));
        assertTrue(exception.getMessage().contains("correlation"));
        verify(screening).screen(transaction, "native-key", actor, "EXECUTION_HELD", "digest");
      }
    }
  }

  @Test
  void disabledPostingModeDoesNotExposeANewScreeningWorkflow() {
    ReflectionTestUtils.setField(guard, "mode", TellerAmlTransactionGuard.Mode.DISABLED);
    assertThrows(GeneralPlatformDomainRuleException.class, guard::validatePreviewMode);
    assertDoesNotThrow(guard::beforeOpeningOrCashSettlement);
    verifyNoInteractions(screening);
  }

  @Test
  void requiredProductionModeCannotStartAndOpeningCannotPostInHold() {
    ReflectionTestUtils.setField(guard, "mode", TellerAmlTransactionGuard.Mode.REQUIRED);
    assertThrows(IllegalStateException.class, guard::validateDeploymentMode);
    assertThrows(GeneralPlatformDomainRuleException.class, guard::beforeOpeningOrCashSettlement);
    verifyNoInteractions(screening);
  }
}
