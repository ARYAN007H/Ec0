package ec0.engine.api

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class Ec0EngineRegistryTest {

    @AfterTest
    fun tearDown() {
        Ec0EngineRegistry.clearForTest()
    }

    @Test
    fun highestPriorityAvailableEngineProviderWins() {
        Ec0EngineRegistry.register(
            object : Ec0EngineProvider {
                override val id = "hybrid-core"
                override val priority = 50
                override fun isAvailable() = true
                override fun descriptor() = EngineBackendDescriptor(
                    id = id,
                    kind = EngineBackendKind.HYBRID_RUST_KOTLIN,
                    version = "1.0.0",
                    cipherSuite = "ML-KEM-768 + X25519 + ChaCha20-Poly1305",
                    nativeCryptoLoaded = false,
                )
            },
        )
        Ec0EngineRegistry.register(
            object : Ec0EngineProvider {
                override val id = "pure-rust-engine"
                override val priority = 100
                override fun isAvailable() = true
                override fun descriptor() = EngineBackendDescriptor(
                    id = id,
                    kind = EngineBackendKind.RUST_NATIVE,
                    version = "2.0.0",
                    cipherSuite = "ML-KEM-768 + X25519 + ChaCha20-Poly1305",
                    nativeCryptoLoaded = true,
                )
            },
        )

        val active = Ec0EngineRegistry.activeDescriptor()
        assertNotNull(active)
        assertEquals("pure-rust-engine", active.id)
        assertEquals(EngineBackendKind.RUST_NATIVE, active.kind)
    }
}
