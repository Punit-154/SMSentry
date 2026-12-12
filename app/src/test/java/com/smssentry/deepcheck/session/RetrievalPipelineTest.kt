package com.smssentry.deepcheck.session

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.smssentry.data.model.DeepCheckUpdate
import com.smssentry.deepcheck.data.OfficialSitesRepository
import com.smssentry.deepcheck.data.TestDatabaseProvider
import com.smssentry.deepcheck.proxy.PrivacyProxyClient
import com.smssentry.deepcheck.proxy.WebContext
import com.smssentry.deepcheck.proxy.WhoisResult
import com.smssentry.di.DispatcherProvider
import com.smssentry.domain.service.DeepCheckListener
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

/**
 * The retrieval step must put internet (WHOIS) and official-site evidence into the model's
 * prompt and the UI timeline. Before the fix the model path never called WHOIS and fed tool
 * errors ("Missing claimed_entity...") into the prompt as if they were evidence.
 */
@RunWith(RobolectricTestRunner::class)
class RetrievalPipelineTest : TestDatabaseProvider() {

    private val sms = "Dear customer, your SBI KYC expires today. Update now: https://sbi-kyc-update.in/login"
    private val officialSites = OfficialSitesRepository(mapOf("sbi" to "onlinesbi.sbi"))
    private val dispatchers = object : DispatcherProvider {
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
    }
    private val proxy = mockk<PrivacyProxyClient> {
        coEvery { isAvailable() } returns true
        coEvery { whois("sbi-kyc-update.in") } returns WhoisResult(LocalDate.now().minusDays(3), "Some Registrar")
        coEvery { search(any(), any(), any()) } returns listOf(
            WebContext("https://sbi.co.in/web/customer-care/kyc", "SBI never asks customers to update KYC through SMS links.")
        )
    }

    private fun session(engine: MockLlmEngine?, updates: MutableList<DeepCheckUpdate>) = DeepCheckSession(
        ApplicationProvider.getApplicationContext<Context>(), engine, allowlistDao, historyDao, null,
        officialSites, proxy, sms, "VM-ALERTS",
        object : DeepCheckListener { override fun onUpdate(update: DeepCheckUpdate) { updates += update } },
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), dispatchers,
    )

    @Test
    fun `model prompt carries whois and official-site evidence, no tool errors`() = runBlocking {
        val engine = MockLlmEngine(listOf("<<<VERDICT:SCAM,0.9,credential_theft>>>\nFake KYC link."))
        val updates = mutableListOf<DeepCheckUpdate>()
        session(engine, updates).run()

        val prompt = engine.prompts.first()
        assertTrue(prompt, prompt.contains("Domain registration (sbi-kyc-update.in): Domain registered very recently"))
        assertTrue(prompt, prompt.contains("does not match official site onlinesbi.sbi"))
        assertFalse(prompt, prompt.contains("Missing"))
        assertFalse(prompt, prompt.contains("Unknown tool"))
        assertTrue(updates.any { it is DeepCheckUpdate.FoundEvidence && it.item.detail.contains("registered very recently") })
    }

    @Test
    fun `web search results reach the prompt fenced as untrusted, entities only`() = runBlocking {
        val engine = MockLlmEngine(listOf("<<<VERDICT:SCAM,0.9,credential_theft>>>\nFake KYC link."))
        session(engine, mutableListOf()).run()

        val prompt = engine.prompts.first()
        val fenced = prompt.substringAfter("<web_results>").substringBefore("</web_results>")
        assertTrue(prompt, fenced.contains("SBI never asks customers to update KYC through SMS links."))
        // only normalized entities go to the proxy: link domain, brand, DLT sender ID; never SMS text
        coVerify(exactly = 1) { proxy.search("sbi-kyc-update.in", "sbi", "VM-ALERTS") }
    }

    @Test
    fun `no-model fallback uses the same evidence`() = runBlocking {
        val updates = mutableListOf<DeepCheckUpdate>()
        session(null, updates).run()

        val evidence = updates.filterIsInstance<DeepCheckUpdate.FoundEvidence>().map { it.item.detail }
        assertTrue(evidence.toString(), evidence.any { it.contains("registered very recently") })
        assertTrue(evidence.toString(), evidence.any { it.contains("does not match official site") })
        val verdict = updates.filterIsInstance<DeepCheckUpdate.FinalVerdict>().single().verdict
        assertTrue(verdict.isScam)
        coVerify(exactly = 0) { proxy.search(any(), any(), any()) } // no model, no quota spent
    }
}
