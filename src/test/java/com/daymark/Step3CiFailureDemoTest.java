package com.daymark;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.fail;

class Step3CiFailureDemoTest {

    @Test
    void intentionallyFailsToDemonstrateBranchProtection() {
        fail("Intentional failure for the Phase 0 Step 3 CI demonstration.");
    }
}
