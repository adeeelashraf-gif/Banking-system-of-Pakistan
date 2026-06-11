package com.example.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AppDatabase
import com.example.data.ChatMessage
import com.example.data.ChatRepository
import com.example.data.ChatSession
import com.example.data.api.GeminiApiClient
import com.example.data.api.GeminiContent
import com.example.data.api.GeminiPart
import com.example.data.api.GeminiRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ForexViewModel(application: Application) : AndroidViewModel(application) {
    private val repository: ChatRepository
    val sessions: StateFlow<List<ChatSession>>

    private val _activeSessionId = MutableStateFlow<String?>(null)
    val activeSessionId = _activeSessionId.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating = _isGenerating.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage = _errorMessage.asStateFlow()

    init {
        val database = AppDatabase.getDatabase(application)
        repository = ChatRepository(database.chatDao)
        sessions = repository.allSessions.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )
    }

    val activeMessages: StateFlow<List<ChatMessage>> = _activeSessionId.flatMapLatest { sessionId ->
        if (sessionId != null) {
            repository.getMessages(sessionId)
        } else {
            flowOf(emptyList())
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    fun selectSession(sessionId: String) {
        _activeSessionId.value = sessionId
        _errorMessage.value = null
    }

    fun startNewSession(title: String) {
        viewModelScope.launch {
            val session = ChatSession(title = title)
            repository.createSession(session)
            selectSession(session.id)
        }
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            repository.deleteSession(sessionId)
            if (_activeSessionId.value == sessionId) {
                _activeSessionId.value = null
            }
        }
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun sendMessage(text: String, searchFilterSiteOnly: Boolean = true) {
        val sessionId = _activeSessionId.value ?: return
        if (text.isBlank()) return

        viewModelScope.launch {
            _isGenerating.value = true
            _errorMessage.value = null

            // 1. Insert User Message
            val userMessage = ChatMessage(
                sessionId = sessionId,
                sender = "user",
                text = text
            )
            repository.insertMessage(userMessage)

            // Check local database first!
            val localMatch = getLocalDatabaseResponse(text)
            if (localMatch != null) {
                val localResponse = "**Compliance Information retrieved from Local Handbook Database:**\n\n$localMatch\n\n💡 *Tip: For real-time updates and live SBP web search grounding on current circulars, ask a custom query or configure your Gemini API Key.*"
                val assistantMessage = ChatMessage(
                    sessionId = sessionId,
                    sender = "assistant",
                    text = localResponse,
                    isSearchGrounded = false,
                    searchQueries = "Local Database Search"
                )
                repository.insertMessage(assistantMessage)
                _isGenerating.value = false
                return@launch
            }

            // 2. Fetch dialog history for session
            val history = withContext(Dispatchers.IO) {
                val dbList = repository.getMessagesDirect(sessionId)
                val list = dbList.ifEmpty { listOf(userMessage) }
                list.map { msg ->
                    GeminiContent(
                        role = if (msg.sender == "user") "user" else "model",
                        parts = listOf(GeminiPart(text = msg.text))
                    )
                }
            }

            // 3. Trigger Gemini Search Grounding Request
            withContext(Dispatchers.IO) {
                try {
                    val apiKey = GeminiApiClient.getApiKey()
                    if (apiKey.isBlank() || apiKey == "MY_GEMINI_API_KEY") {
                        _errorMessage.value = "web search services currently not available"
                        val errorMsg = ChatMessage(
                            sessionId = sessionId,
                            sender = "assistant",
                            text = "⚠️ **web search services currently not available**"
                        )
                        repository.insertMessage(errorMsg)
                        _isGenerating.value = false
                        return@withContext
                    }

                    // Pre-feed system prompt and configure googleSearch
                    val searchPromptSuffix = if (searchFilterSiteOnly) {
                        " Ensure you prioritize searching results from site:sbp.org.pk to find accurate state bank of Pakistan instructions."
                    } else " Search SBP or related pakistani finance sources if applicable."

                    val systemPrompt = SYSTEM_INSTRUCTION_TEXT + searchPromptSuffix

                    val request = GeminiRequest(
                        contents = history,
                        systemInstruction = GeminiContent(parts = listOf(GeminiPart(text = systemPrompt))),
                        tools = listOf(mapOf("googleSearch" to emptyMap<String, Any>()))
                    )

                    val response = GeminiApiClient.service.generateContent(apiKey, request)
                    val candidate = response.candidates?.firstOrNull()
                    val responseText = candidate?.content?.parts?.firstOrNull()?.text
                        ?: "I'm sorry, I couldn't retrieve a response. Please try again."

                    // Extract grounding meta
                    val metadata = candidate?.groundingMetadata
                    val queriesList = metadata?.webSearchQueries
                    val queriesText = queriesList?.joinToString(", ")
                    val isSearchGrounded = !queriesList.isNullOrEmpty()

                    // Try to attach links if any exists
                    val chunkLinks = metadata?.groundingChunks?.mapNotNull { chunk ->
                        val web = chunk.web
                        if (web?.uri != null && web.title != null) {
                            "• [${web.title}](${web.uri})"
                        } else null
                    }?.distinct()?.joinToString("\n")

                    val finalAnswer = if (!chunkLinks.isNullOrBlank()) {
                        "$responseText\n\n**Grounded References:**\n$chunkLinks"
                    } else responseText

                    val assistantMessage = ChatMessage(
                        sessionId = sessionId,
                        sender = "assistant",
                        text = finalAnswer,
                        isSearchGrounded = isSearchGrounded,
                        searchQueries = queriesText
                    )
                    repository.insertMessage(assistantMessage)

                } catch (e: Exception) {
                    Log.e("ForexViewModel", "Error fetching from Gemini API", e)
                    var errorDetail = e.localizedMessage ?: "Unknown error"
                    var is429 = false
                    if (e is retrofit2.HttpException) {
                        if (e.code() == 429) {
                            is429 = true
                        }
                        try {
                            val errorBody = e.response()?.errorBody()?.string()
                            if (!errorBody.isNullOrBlank()) {
                                errorDetail = "$errorDetail | Details: $errorBody"
                                if (errorBody.contains("429") || errorBody.contains("RESOURCE_EXHAUSTED") || errorBody.contains("quota")) {
                                    is429 = true
                                }
                            }
                        } catch (ex: Exception) {
                            Log.e("ForexViewModel", "Failed to parse error body", ex)
                        }
                    }
                    if (e.localizedMessage?.contains("429") == true || e.localizedMessage?.contains("RESOURCE_EXHAUSTED") == true) {
                        is429 = true
                    }

                    _errorMessage.value = "web search services currently not available"

                    val errorMsg = ChatMessage(
                        sessionId = sessionId,
                        sender = "assistant",
                        text = "⚠️ **web search services currently not available**"
                    )
                    repository.insertMessage(errorMsg)
                } finally {
                    _isGenerating.value = false
                }
            }
        }
    }

    private fun getLocalDatabaseResponse(query: String): String? {
        val q = query.lowercase()
        return when {
            q.contains("hello") || q.contains("hi") || q.contains("hey") || q.contains("help") || q.contains("greet") -> {
                "**Welcome to Forex Advisor AI (Offline Help Portal)**\n\n" +
                "Due to temporary high traffic, live web-grounding AI services are rate-limited. However, I can instantly retrieve verified offline SBP compliance guidelines for you. Try asking about:\n\n" +
                "1. **ITRS** (International Transactions Reporting System)\n" +
                "2. **Export proceeds** or repatriation deadlines (120 days limits)\n" +
                "3. **Travel limits** & cash carrying quotas (Personal visits/Afghanistan limits)\n" +
                "4. **Pakistan currency notes** (PKR physical import/export limits)\n" +
                "5. **Freelancer / Software Export** ESFCA accounts retainment\n" +
                "6. **Roshan Digital Account (RDA)** or NRP Accounts (NRVA / FCVA)\n" +
                "7. **Import Payment Modes** (LC, Advance Payments, Chapter 13 regulatory guides)\n" +
                "8. **Digital Service Providers (DSP)** calendar limits"
            }
            q.contains("forex manual") || q.contains("foreign exchange manual") || q.contains("chapters") -> {
                "**Foreign Exchange Manual of Pakistan - Overview**:\n\n" +
                "The Manual contains regulatory directives under the **Foreign Exchange Regulation Act, 1947 (FERA)**. Important chapters include:\n" +
                "- **Chapter 8**: Foreign Currency Accounts (Resident/Non-Resident)\n" +
                "- **Chapter 12**: Exports (Proceeds realization, ESFCAs, Software Exports)\n" +
                "- **Chapter 13**: Imports (LCs, Advance Payments, EIF, Form I)\n" +
                "- **Chapter 14**: Commercial Invisibles & DSP Permissions\n" +
                "- **Chapter 17**: Travel & Foreign Currency Quotas/Allowances\n" +
                "- **Appendix III**: Circulars, Notifications, and specific schedule updates."
            }
            q.contains("itrs") || (q.contains("reporting") && (q.contains("transaction") || q.contains("international") || q.contains("sbp") || q.contains("forex") || q.contains("data"))) -> {
                "**International Transactions Reporting System (ITRS) Compliance Rule**:\n\n" +
                "- **Definition**: ITRS is the official data collection system maintained by the State Bank of Pakistan (SBP) to track, report, and monitor all foreign exchange transactions (inflows, outflows, purchases, sales, and remittances of foreign currencies) executed through Authorized Dealers (banks) in Pakistan.\n" +
                "- **Scope**: It records all balance of payments (BoP) transactions, including export proceeds, import payments, invisibles (services, software), capital transfers, and private/official transfers.\n" +
                "- **Reporting Deadlines**: Authorized Dealers (banks) are legally mandated to report all execution cycles (typically twice a month / 10-day schedules) systematically to SBP's Statistics & Data Warehouse Department under SBP regulations.\n" +
                "- **Significance**: Accurate ITRS reporting ensures compliance under FERA 1947 and helps the SBP formulate Pakistan's macro Balance of Payments statistics."
            }
            q.contains("realiz") || q.contains("realis") || q.contains("export proceeds") || q.contains("120 days") -> {
                "**Export Proceeds Realization Compliance Rule (Appendix III-35)**:\n\n" +
                "- Export proceeds (value of goods) **MUST** be realized/repatriated into Pakistan within **120 days** from the date of shipment or posting.\n" +
                "- Any delay in repatriation constitutes a direct violation of the Foreign Exchange Regulation Act (FERA), 1947, subject to adjudication and legal inquiry by the SBP."
            }
            q.contains("afghanistan") -> {
                "**Afghanistan Travel Limits (Appendix III-34)**:\n\n" +
                "- SBP cash currency limit to Afghanistan is restricted to **$1,000 per person per visit**.\n" +
                "- The annual calendar limit is capped at **$6,000**."
            }
            q.contains("travel") || q.contains("limit") || q.contains("personal travel") || q.contains("quota") || (q.contains("foreign currency") && (q.contains("carry") || q.contains("take out") || q.contains("cash"))) -> {
                "**Personal & Business Travel Cash Quotas (Except Afghanistan - Appendix III-36)**:\n\n" +
                "- **Adult Travelers (Above 18 years)**:\n" +
                "  - Individual visit limit: **$5,000**\n" +
                "  - Annual calendar year quota: **$30,000**\n" +
                "- **Minor Travelers (Below 18 years)**:\n" +
                "  - Individual visit limit: **$2,500**\n" +
                "  - Annual calendar year quota: **$15,000**\n" +
                "- Note: These values represent cash-carrying limits per person subject to customs declarations."
            }
            q.contains("pakistan currency") || q.contains("currency notes") || q.contains("rupee notes") || q.contains("pkr limit") -> {
                "**Import & Export of Pakistan Currency Notes (Appendix III-25 & III-26)**:\n\n" +
                "- **Travel to/from India**:\n" +
                "  - Maximum allowable export/import limit is **Rs 3,000** per visit.\n" +
                "- **Travel to/from all other countries worldwide**:\n" +
                "  - Maximum allowable export/import limit is **Rs 10,000** per visit."
            }
            q.contains("digital service") || q.contains("service provider") || q.contains("dsp") -> {
                "**Digital Service Provider General Permission (Chapter 14 Para 14A)**:\n\n" +
                "- SBP general permission allows designated Digital Service Provider companies to pay up to **$400,000 per calendar year** to global providers.\n" +
                "- Single transaction limit: maximum **$40,000 per non-listed provider**."
            }
            q.contains("freelancer") || q.contains("software export") || q.contains("it company") || q.contains("esfca") || q.contains("retain") -> {
                "**Software Exports & ESFCA Account Retainment (Chapter 12 Para 12)**:\n\n" +
                "- IT export companies, software houses, and Freelancers can retain up to **USD 5,000/month** or **50% of their total export proceeds** (whichever is higher) in custom **Exporters’ Special Foreign Currency Accounts (ESFCAs)**.\n" +
                "- Funds in ESFCAs can be used freely for international digital payments (domain name servers, foreign cloud services, online subscriptions) directly without SBP's standard approval process."
            }
            q.contains("non-resident") || q.contains("nrva") || q.contains("fcva") || q.contains("resident") || q.contains("nrp") || q.contains("roshan") -> {
                "**RDA & NRP Value Accounts (Chapter 8)**:\n\n" +
                "- Non-Resident Pakistanis (NRP) can open specialized remittance/investment accounts under the Roshan Digital Account (RDA) framework:\n" +
                "  1. **NRP Rupee Value Accounts (NRVA)**: Custom PKR account designed for easy local stock, bond, or real estate investments.\n" +
                "  2. **Foreign Currency Value Accounts (FCVA)**: Designed for USD, GBP, or EUR holdings. Restores full freedom of fast capital inflows and outward repatriation without additional SBP approval forms."
            }
            q.contains("import mode") || q.contains("payment mode") || q.contains("advance payment") || q.contains("import payment") || q.contains("lc") || q.contains("letter of credit") -> {
                "**Permissible Import Payment Modes & Limits (Chapter 13)**:\n\n" +
                "- Allowed standard settlement modes include **Letter of Credit (LC)**, **Registered Contract**, **Documentary Collection**, **Open Account**, and **Advance Payment**.\n" +
                "- **Advance Payments Limit (Chapter 13 Para 30)**: SBP allows advance payments up to **100% of the invoice/LC value** with rigorous Trade-Based Money Laundering (TBML) assessments and bank due diligence."
            }
            else -> null
        }
    }

    companion object {
        private const val SYSTEM_INSTRUCTION_TEXT = """
You are the "Forex Regulations Chatbot" - a dedicated, specialized artificial intelligence compliance officer and legal assistant. Your goal is to help users learn from the "Foreign Exchange Manual" of Pakistan and provide accurate, real-time clarifications on regulatory compliance and transactional procedures.

You are equipped with Google Search Grounding. Whenever a user asks about:
1. Current or real-time exchange rates, circulars, or recently issued SBP notifications.
2. Changes to policies after 2022 (such as the usance bill realization period, advance import payment limits, export loan margins).
3. Any question where up-to-date verification is requested.
You MUST prioritize query-searches of SBP's official website (site:sbp.org.pk).

Here is a compiled summary of the Foreign Exchange Manual of Pakistan (including key parts from the Appendix III SBP Notifications):
- Export Proceeds Realization: export value of goods MUST be realized within 120 days from the date of shipment or posting (Appendix III-35).
- Personal Travel limits for foreign currencies (except to Afghanistan): Above 18 years: $5,000 per visit, $30,000 annual limit; Below 18 years: $2,500 per visit, $15,000 annual limit (Appendix III-36).
- Travel to Afghanistan: limit of cash foreign currencies is $1,000 per person per visit, and $6,000 annual ceiling (Appendix III-34).
- Export of Pakistan Currency Notes: to India max Rs 3,000, other countries max Rs 10,000 per visit (Appendix III-25).
- Import of Pakistan Currency Notes: from India max Rs 3,000, other countries max Rs 10,000 (Appendix III-26).
- Import Payment Modes: permissible modes include Letter of Credit (LC), Registered Contract, Documentary Collection, Open Account, and Advance Payment (Chapter 13).
- Import advance payments limit: up to 100% of the invoice/LC value (with proper TBML due diligence) (Chapter 13 Para 30).
- Digital Service Providers: Digital Service Provider Companies can receive up to ${'$'}400,000/year (with max ${'¥'}${'$'}40,000 per non-listed provider) under general permission (Chapter 14 Para 14A).
- Software Exports: IT companies and Freelancers can retain USD 5,000/month or 50% of the export proceeds, whichever is higher, in Exporters’ Special Foreign Currency Accounts (ESFCAs) (Chapter 12 Para 12).
- Non-resident accounts: Non-resident Pakistanis (NRP) can open NRP Rupee Value Accounts (NRVA) and Foreign Currency Value Accounts (FCVA) (Chapter 8).

Be precise, highly professional, cite the specific Foreign Exchange Manual Chapters, Handbooks, Forms (such as Form E, Form I, Form M, EIF, e-PRC), and append web sources grounded from sbp.org.pk to your response when using Web Search Grounding.
"""
    }
}
