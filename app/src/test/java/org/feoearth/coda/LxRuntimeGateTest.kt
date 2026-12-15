// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LxRuntimeGateTest {
    @Test fun callersShareOneLoadAndAStaleGenerationCannotCommit() {
        val gate = LxRuntimeGate()
        val lead = gate.begin("a", "one", false) as LxRuntimeGate.Admission.Lead
        val join = gate.begin("a", "one", false) as LxRuntimeGate.Admission.Join
        assertEquals(lead.generation, join.generation)
        val replacement = gate.begin("a", "two", false) as LxRuntimeGate.Admission.Lead
        assertFalse(gate.succeed("a", lead.generation))
        assertTrue(gate.succeed("a", replacement.generation))
        assertEquals(LxRuntimeGate.Phase.Ready, gate.phase("a"))
        gate.release("a")
        assertEquals(LxRuntimeGate.Phase.Idle, gate.phase("a"))
        assertFalse(gate.fail("a", replacement.generation, "过期", false))
    }

    @Test fun anIsolatedSourceStaysOutOfAutomaticLoadsUntilCleared() {
        val gate = LxRuntimeGate()
        val lead = gate.begin("a", "one", false) as LxRuntimeGate.Admission.Lead
        assertTrue(gate.fail("a", lead.generation, "脚本加载超时", true))
        assertTrue(gate.isIsolated("a"))
        assertTrue(gate.begin("a", "one", false) is LxRuntimeGate.Admission.Reject)
        val forced = gate.begin("a", "one", true) as LxRuntimeGate.Admission.Lead
        gate.release("a")
        assertEquals(LxRuntimeGate.Phase.Idle, gate.phase("a"))
        assertFalse(gate.succeed("a", forced.generation))
        gate.isolate("a", "上次加载未正常结束，已停止自动加载")
        assertEquals(LxRuntimeGate.Phase.Failed, gate.phase("a"))
        assertTrue(gate.begin("a", "one", false) is LxRuntimeGate.Admission.Reject)
        gate.clearIsolation("a")
        assertEquals(LxRuntimeGate.Phase.Idle, gate.phase("a"))
        assertTrue(gate.begin("a", "one", false) is LxRuntimeGate.Admission.Lead)
    }
}
