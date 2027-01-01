import com.abapkit.core.AdtProjectScanner;
import com.abapkit.core.PlanState;
import com.abapkit.core.AgentOrchestrator;
import com.abapkit.core.ByokLlmClient;
import com.abapkit.core.ChatHistoryStore;
import com.abapkit.core.CheckpointStore;
import com.abapkit.core.ContextCompactor;
import com.abapkit.core.CustomObjectScanner;
import com.abapkit.core.HookRunner;
import com.abapkit.core.Json;
import com.abapkit.core.LlmConfig;
import com.abapkit.core.LlmProvider;
import com.abapkit.core.LocalWorkspaceTools;
import com.abapkit.core.McpStdioClient;
import com.abapkit.core.McpTool;
import com.abapkit.core.MemoryStore;
import com.abapkit.core.ModelCatalogService;
import com.abapkit.core.ModelRouter;
import com.abapkit.core.PermissionPolicy;
import com.abapkit.core.PermissionPolicy.ChatMode;
import com.abapkit.core.PermissionPolicy.Decision;
import com.abapkit.core.PlanChecklistParser;
import com.abapkit.core.ProjectRulesLoader;
import com.abapkit.core.SapConnectionConfig;
import com.abapkit.core.SapLogonGuard;
import com.abapkit.core.SapSystemProfile;
import com.abapkit.core.SessionTelemetry;
import com.abapkit.core.SubAgentManager;
import com.abapkit.core.SystemSafetyPolicy;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class CoreSelfTest {
    public static void main(String[] args) throws Exception {
        testJson();
        testLogonGuard();
        testModelCatalogAndRouter();
        testStudioParityFeatures();
        testLiveJavaToNodeMcpAndByokLoop();
        System.out.println("ALL CORE SELF-TESTS PASSED");
    }

    private static void testModelCatalogAndRouter() throws Exception {
        // Key-prefix auto-detection
        check(ModelCatalogService.detectFromApiKey("sk-ant-api03-xyz").provider() == LlmProvider.ANTHROPIC, "Detect Anthropic");
        check(ModelCatalogService.detectFromApiKey("AIzaSyTest123").provider() == LlmProvider.GEMINI, "Detect Gemini");
        check(ModelCatalogService.detectFromApiKey("sk-or-v1-abc").baseUrl().contains("openrouter.ai"), "Detect OpenRouter");
        check(ModelCatalogService.detectFromApiKey("gsk_abc123").baseUrl().contains("groq.com"), "Detect Groq");
        check(ModelCatalogService.detectFromApiKey("sk-proj-xyz").baseUrl().contains("api.openai.com"), "Detect OpenAI");
        check(ModelCatalogService.detectFromApiKey("custom-token") == null, "Unknown key returns null");

        // Tier classification
        check(ModelCatalogService.classifyTier("claude-haiku-5-5") == ModelCatalogService.Tier.FAST, "haiku = FAST");
        check(ModelCatalogService.classifyTier("claude-sonnet-5-6") == ModelCatalogService.Tier.BALANCED, "sonnet 5 = BALANCED");
        check(ModelCatalogService.classifyTier("claude-opus-5-6") == ModelCatalogService.Tier.REASONING, "opus 5 = REASONING");
        check(ModelCatalogService.classifyTier("gpt-4.1-mini") == ModelCatalogService.Tier.FAST, "mini = FAST");
        check(ModelCatalogService.classifyTier("claude-sonnet-4-20250514") == ModelCatalogService.Tier.BALANCED, "sonnet = BALANCED");
        check(ModelCatalogService.classifyTier("claude-opus-4-20250514") == ModelCatalogService.Tier.REASONING, "opus = REASONING");
        check(ModelCatalogService.classifyTier("o3") == ModelCatalogService.Tier.REASONING, "o3 = REASONING");
        check(ModelCatalogService.classifyTier("gemini-2.5-pro") == ModelCatalogService.Tier.REASONING, "gemini-2.5-pro = REASONING");

        ModelCatalogService.clearCache();
        check(ModelCatalogService.getCachedModels(LlmProvider.ANTHROPIC, "https://api.anthropic.com").isEmpty(),
                "No dummy models when cache is empty");

        var profiles = List.of(
                new SapSystemProfile("dev", "DEV", "https://dev:44300", "100", "00", "ADARS", false),
                new SapSystemProfile("qas", "QAS", "https://qas:44300", "200", "01", "ADARS", true)
        );
        String serialized = SapSystemProfile.serializeList(profiles);
        var restored = SapSystemProfile.parseList(serialized);
        check(restored.size() == 2 && "QAS (200)".equals(restored.get(1).displayLabel()), "SapSystemProfile round-trip");

        // Live model discovery mocks (Anthropic / OpenAI / Gemini)
        HttpServer mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String url = "http://127.0.0.1:" + mock.getAddress().getPort();
        mock.createContext("/v1/models", ex -> respondJson(ex,
                "{\"data\":[{\"id\":\"claude-haiku-5-5\"},{\"id\":\"claude-sonnet-5-6\"},{\"id\":\"claude-opus-5-6\"}]}"));
        mock.createContext("/models", ex -> respondJson(ex,
                "{\"data\":[{\"id\":\"gpt-4.1-mini\"},{\"id\":\"gpt-4.1\"},{\"id\":\"o3\"},{\"id\":\"text-embedding-3-large\"}]}"));
        mock.createContext("/v1beta/models", ex -> respondJson(ex,
                "{\"models\":[{\"name\":\"models/gemma-4-26b-a4b-it\",\"supportedGenerationMethods\":[\"generateContent\"]},{\"name\":\"models/gemini-2.5-flash-preview-tts\",\"supportedGenerationMethods\":[\"generateContent\"]},{\"name\":\"models/gemini-2.5-flash\",\"supportedGenerationMethods\":[\"generateContent\"]},{\"name\":\"models/gemini-2.5-pro\",\"supportedGenerationMethods\":[\"generateContent\"]},{\"name\":\"models/text-embedding-004\",\"supportedGenerationMethods\":[\"embedContent\"]}]}"));
        mock.start();
        try {
            ModelCatalogService svc = new ModelCatalogService();
            var aModels = svc.fetchLiveModels(LlmProvider.ANTHROPIC, "sk-ant-test", url);
            check(aModels.size() == 3, "Anthropic live models count: " + aModels.size());
            var oModels = svc.fetchLiveModels(LlmProvider.OPENAI_COMPATIBLE, "sk-test", url);
            check(oModels.size() == 3, "OpenAI should filter embedding model, got " + oModels.size());
            check(ModelCatalogService.isNonChatModel("gemini-2.5-flash-image"), "Must filter -image models");
            check(ModelCatalogService.isNonChatModel("gemini-2.5-flash-preview-tts"), "Must filter tts models");
            check(!ModelCatalogService.isNonChatModel("gemini-2.5-flash"), "Must keep gemini-2.5-flash");
            var gModels = svc.fetchLiveModels(LlmProvider.GEMINI, "AIza-test", url);
            check(gModels.stream().noneMatch(m -> m.id().contains("tts")), "Gemini must filter TTS models");
            check("gemini-2.5-flash".equals(gModels.get(0).id()) || "gemini-2.5-pro".equals(gModels.get(0).id()),
                    "Gemini flagship should rank ahead of gemma, got " + gModels.get(0).id());
            LlmConfig gAuto = new LlmConfig(LlmProvider.GEMINI, "AIza-test", url, "gemini-2.5-flash", 8, 30, true);
            var hiRoute = ModelRouter.selectForTask(gAuto, "Hi", null, gModels);
            check("gemini-2.5-flash".equals(hiRoute.modelId()) && hiRoute.tier() == ModelCatalogService.Tier.FAST,
                    "Hi should route to gemini-2.5-flash FAST, got " + hiRoute);
            ModelRouter.markModelUnavailable("gemini-2.5-flash", "HTTP 404");
            check(!ModelRouter.isModelHealthy("gemini-2.5-flash"), "404 model should be blacklisted for session");
            ModelRouter.clearCooldowns();

            // Flagship gemini-* preferred over gemma-* even on BALANCED tasks
            var mixedCatalog = List.of(
                    new ModelCatalogService.ModelInfo("gemma-4-26b-a4b-it", ModelCatalogService.Tier.BALANCED),
                    new ModelCatalogService.ModelInfo("gemini-3.1-flash-lite", ModelCatalogService.Tier.FAST)
            );
            var balancedPick = ModelRouter.selectForTask(gAuto, "Write a simple ABAP SELECT example from MARA", null, mixedCatalog);
            check("gemini-3.1-flash-lite".equals(balancedPick.modelId()),
                    "Should prefer gemini-3.1-flash-lite over gemma, got " + balancedPick.modelId());

            // PermissionPolicy tests (Ask / Edit / Agent modes + destructive protection)
            PermissionPolicy policy = new PermissionPolicy();
            check(policy.evaluate(ChatMode.ASK, "SearchObject") == Decision.ALLOW, "Ask allows reads");
            check(policy.evaluate(ChatMode.ASK, "ModifyClassSource") == Decision.DENY, "Ask denies edits");
            check(policy.evaluate(ChatMode.EDIT_CONFIRM, "ModifyClassSource") == Decision.ASK_USER, "Edit asks before modify");
            check(policy.evaluate(ChatMode.AGENT_AUTO, "ModifyClassSource") == Decision.ALLOW, "Agent auto-allows modify");
            check(policy.evaluate(ChatMode.AGENT_AUTO, "DeleteObject") == Decision.ASK_USER, "Agent STILL asks before DeleteObject");
            policy.allowForSession("ModifyClassSource");
            check(policy.evaluate(ChatMode.EDIT_CONFIRM, "ModifyClassSource") == Decision.ALLOW, "Session allow works");
            policy.allowForSession("DeleteObject");
            check(policy.evaluate(ChatMode.EDIT_CONFIRM, "DeleteObject") == Decision.ASK_USER, "DeleteObject always asks");
            // CallSapTool unwrap prevents bypassing permission policy in lean mode
            Map<String, Object> wrappedDel = Map.of("name", "DeleteObject", "args", Map.of("object_uri", "/sap/bc/adt/oo/classes/zcl_x"));
            check(policy.evaluate(ChatMode.AGENT_AUTO, "CallSapTool", wrappedDel) == Decision.ASK_USER,
                    "CallSapTool{DeleteObject} must STILL ask in Agent mode");
            check(policy.evaluate(ChatMode.ASK, "CallSapTool", wrappedDel) == Decision.DENY,
                    "CallSapTool{DeleteObject} must be DENIED in Ask mode");
            check("DeleteObject".equals(PermissionPolicy.unwrap("CallSapTool", wrappedDel).toolName()),
                    "unwrap must reveal inner tool name");
            System.out.println("[PASS] PermissionPolicy (Ask/Edit/Agent + destructive guard + CallSapTool unwrap)");

            // Task-based Auto routing
            LlmConfig autoCfg = new LlmConfig(LlmProvider.ANTHROPIC, "sk-ant-test", url, "claude-sonnet-5-6", 8, 30, true);
            var fast = ModelRouter.selectForTask(autoCfg, "Search Z* classes in SAP", null, aModels);
            check("claude-sonnet-5-6".equals(fast.modelId()) && fast.tier() == ModelCatalogService.Tier.BALANCED, "Search -> BALANCED (never Haiku)");
            var balanced = ModelRouter.selectForTask(autoCfg, "Update method calculate_total in ZCL_ORDER", null, aModels);
            check("claude-sonnet-5-6".equals(balanced.modelId()) && balanced.tier() == ModelCatalogService.Tier.BALANCED, "Edit -> BALANCED");
            var deep = ModelRouter.selectForTask(autoCfg, "Analyze this ST22 short dump root cause and refactor", null, aModels);
            check("claude-opus-5-6".equals(deep.modelId()) && deep.tier() == ModelCatalogService.Tier.REASONING, "Dump/refactor -> REASONING");
            var hiRouteAnthropic = ModelRouter.selectForTask(autoCfg, "hi", null, aModels);
            check(hiRouteAnthropic.tier() == ModelCatalogService.Tier.FAST, "Greeting -> FAST");

            // Sub-agent role routing
            check(ModelRouter.selectForTask(autoCfg, "Inspect callers", "researcher", aModels).tier() == ModelCatalogService.Tier.FAST, "researcher -> FAST");
            check(ModelRouter.selectForTask(autoCfg, "Audit security", "reviewer", aModels).tier() == ModelCatalogService.Tier.REASONING, "reviewer -> REASONING");
            check(ModelRouter.selectForTask(autoCfg, "Verify syntax", "verifier", aModels).tier() == ModelCatalogService.Tier.BALANCED, "verifier -> BALANCED");

            // Manual pin bypasses auto routing
            LlmConfig pinned = autoCfg.withModel("claude-haiku-5-5", false);
            var manual = ModelRouter.selectForTask(pinned, "Analyze ST22 short dump root cause", null, aModels);
            check("claude-haiku-5-5".equals(manual.modelId()) && !manual.autoSelected(), "Manual pin respected");
        } finally {
            mock.stop(0);
        }
        System.out.println("[PASS] ModelCatalogService auto-detect/discovery & ModelRouter");
    }

    private static void testJson() {
        String sample = "{\"str\":\"hello\\n\\\"world\\\"\",\"num\":42,\"flt\":3.5,\"ok\":true,\"nil\":null,\"arr\":[1,2,{\"k\":\"v\"}]}";
        Map<String, Object> parsed = Json.parseObject(sample);
        check("hello\n\"world\"".equals(parsed.get("str")), "JSON string unescape");
        check(Integer.valueOf(42).equals(parsed.get("num")), "JSON int");
        check(Double.valueOf(3.5).equals(parsed.get("flt")), "JSON float");
        check(Boolean.TRUE.equals(parsed.get("ok")), "JSON bool");
        check(parsed.get("nil") == null, "JSON null");
        String roundTrip = Json.stringify(parsed);
        check(Json.parseObject(roundTrip).equals(parsed), "JSON round-trip");
        System.out.println("[PASS] Json parser & serializer");
    }

    private static void testLogonGuard() {
        SapConnectionConfig cfg = new SapConnectionConfig(
                "node", "server.js", "https://sap.test:44300", "100", "00", "DEV", "wrong",
                true, false, true, false
        );
        SapLogonGuard.clearAll();
        check(!SapLogonGuard.isPaused(cfg), "Guard initially open");
        check(SapLogonGuard.looksLikeAuthRejection("SearchObject failed (HTTP 401 Unauthorized)"), "Detect 401");
        SapLogonGuard.recordRejection(cfg, "HTTP 401");
        check(SapLogonGuard.isPaused(cfg), "Guard paused after rejection");
        SapLogonGuard.clear(cfg);
        check(!SapLogonGuard.isPaused(cfg), "Guard cleared");
        System.out.println("[PASS] SapLogonGuard");
    }

    private static void testLiveJavaToNodeMcpAndByokLoop() throws Exception {
        SapConnectionConfig sapCfg = new SapConnectionConfig(
                "node",
                // Set ABAPKIT_MCP_INDEX to the built abapkit-mcp entry point (dist/src/index.js).
                System.getenv().getOrDefault("ABAPKIT_MCP_INDEX", "C:\\Development\\abapkit-mcp\\dist\\src\\index.js"),
                "", "100", "00", "", "",
                true, false, true, false
        );

        // Mock Anthropic + OpenAI + Gemini BYOK endpoints
        AtomicInteger anthropicCalls = new AtomicInteger();
        AtomicInteger openaiCalls = new AtomicInteger();
        AtomicInteger geminiCalls = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        server.createContext("/v1/messages", ex -> {
            int n = anthropicCalls.incrementAndGet();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (n == 1) {
                respondJson(ex, "{\"content\":[{\"type\":\"tool_use\",\"id\":\"tu_1\",\"name\":\"ListSapTools\",\"input\":{\"category\":\"cds\"}}]}");
            } else {
                check(body.contains("CreateCDS"), "Anthropic tool result should include CreateCDS");
                respondJson(ex, "{\"content\":[{\"type\":\"text\",\"text\":\"Anthropic OK: found CDS tools.\"}]}");
            }
        });

        server.createContext("/chat/completions", ex -> {
            int n = openaiCalls.incrementAndGet();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (n == 1) {
                respondJson(ex, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[{\"id\":\"oc_1\",\"type\":\"function\",\"function\":{\"name\":\"ListSapTools\",\"arguments\":\"{\\\"category\\\":\\\"atc\\\"}\"}}]}}]}");
            } else {
                check(body.contains("RunAtcCheck"), "OpenAI tool result should include RunAtcCheck");
                respondJson(ex, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OpenAI OK: ATC tool found.\"}}]}");
            }
        });

        server.createContext("/v1beta/models/", ex -> {
            check(ex.getRequestURI().getQuery() == null || !ex.getRequestURI().getQuery().contains("key="),
                    "Gemini API key must NOT be in URL query string");
            check("AIza-test".equals(ex.getRequestHeaders().getFirst("x-goog-api-key")),
                    "Gemini API key must be sent in x-goog-api-key header");
            int n = geminiCalls.incrementAndGet();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (n == 1) {
                respondJson(ex, "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"name\":\"DescribeSapTool\",\"args\":{\"name\":\"SearchObject\"}},\"thoughtSignature\":\"sig-abc-123\"}]}}]}");
            } else {
                check(body.contains("sig-abc-123"), "Gemini must echo thoughtSignature back on functionCall");
                check(body.contains("SearchObject"), "Gemini tool result should include SearchObject");
                respondJson(ex, "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Gemini OK: described SearchObject.\"}]}}]}");
            }
        });
        server.start();

        try (McpStdioClient mcp = new McpStdioClient(sapCfg)) {
            mcp.start();
            List<McpTool> tools = mcp.listTools();
            check(tools.size() >= 68, "Expected >= 68 tools in lean mode, got " + tools.size());
            System.out.println("[PASS] Live Java -> Node MCP stdio (" + tools.size() + " tools loaded)");

            ByokLlmClient llm = new ByokLlmClient();
            AgentOrchestrator agent = new AgentOrchestrator(llm, mcp);

            String aReply = agent.ask(new LlmConfig(LlmProvider.ANTHROPIC, "sk-test", baseUrl, "claude-test", 5, 15),
                    "List CDS tools", null);
            check(aReply.contains("Anthropic OK"), "Anthropic multi-turn reply: " + aReply);
            System.out.println("[PASS] BYOK Anthropic multi-turn tool-calling loop");

            agent.resetHistory();
            String oReply = agent.ask(new LlmConfig(LlmProvider.OPENAI_COMPATIBLE, "sk-test", baseUrl, "gpt-test", 5, 15),
                    "Check helper sync", null);
            check(oReply.contains("OpenAI OK"), "OpenAI multi-turn reply: " + oReply);
            System.out.println("[PASS] BYOK OpenAI-compatible multi-turn tool-calling loop");

            agent.resetHistory();
            String gReply = agent.ask(new LlmConfig(LlmProvider.GEMINI, "AIza-test", baseUrl, "gemini-test", 5, 15),
                    "Describe SearchObject", null);
            check(gReply.contains("Gemini OK"), "Gemini multi-turn reply: " + gReply);
            System.out.println("[PASS] BYOK Gemini multi-turn tool-calling loop");

            // Test Sub-Agent filtering & end-to-end spawn -> verify -> list -> wait
            check(!SubAgentManager.isReadOnlyTool(new McpTool("CreateClass", "", Map.of())), "CreateClass must be blocked in read-only");
            check(!SubAgentManager.isReadOnlyTool(new McpTool("DeleteObject", "", Map.of())), "DeleteObject must be blocked in read-only");
            check(!SubAgentManager.isReadOnlyTool(new McpTool("CallSapTool", "", Map.of())), "CallSapTool must be blocked in read-only");
            check(!SubAgentManager.isReadOnlyTool(new McpTool("spawn_agent", "", Map.of())), "spawn_agent must be blocked in child");
            check(SubAgentManager.isReadOnlyTool(new McpTool("SearchObject", "", Map.of())), "SearchObject allowed in read-only");
            check(SubAgentManager.isReadOnlyTool(new McpTool("WhereUsed", "", Map.of())), "WhereUsed allowed in read-only");
            check(SubAgentManager.isReadOnlyTool(new McpTool("CodeSearch", "", Map.of())), "CodeSearch allowed in read-only");

            // Test smart per-task tool pruning (cuts token count drastically)
            var fullSet = List.of(
                    new McpTool("SearchObject", "", Map.of()),
                    new McpTool("WhereUsed", "", Map.of()),
                    new McpTool("CodeSearch", "", Map.of()),
                    new McpTool("GetClass", "", Map.of()),
                    new McpTool("GetClassMethod", "", Map.of()),
                    new McpTool("CheckSyntax", "", Map.of()),
                    new McpTool("CreateClass", "", Map.of()),
                    new McpTool("DeleteObject", "", Map.of()),
                    new McpTool("GetCDS", "", Map.of()),
                    new McpTool("CreateCDS", "", Map.of()),
                    new McpTool("GetTable", "", Map.of()),
                    new McpTool("QueryTable", "", Map.of()),
                    new McpTool("GetTransports", "", Map.of()),
                    new McpTool("CreateTransport", "", Map.of()),
                    new McpTool("ListSapTools", "", Map.of()),
                    new McpTool("DescribeSapTool", "", Map.of()),
                    new McpTool("CallSapTool", "", Map.of())
            );
            var cdsSubset = AgentOrchestrator.selectRelevantTools("Read CDS view ZI_ORDERS", null, fullSet);
            check(cdsSubset.size() == fullSet.size(), "Every tool must be offered every turn (no keyword pruning)");
            check(cdsSubset.stream().anyMatch(t -> "DeleteObject".equals(t.name())), "DeleteObject stays offered; the permission layer gates it");
            System.out.println("[PASS] Full tool set offered every turn");

            // Anthropic wire format: prompt-cache breakpoints, merged tool_results, output budget
            List<ByokLlmClient.LlmMessage> wireHistory = List.of(
                    ByokLlmClient.LlmMessage.user("read ZCL_A"),
                    ByokLlmClient.LlmMessage.assistant("", List.of(
                            new ByokLlmClient.ToolCall("t1", "GetClass", Map.of()),
                            new ByokLlmClient.ToolCall("t2", "GetTable", Map.of()))),
                    ByokLlmClient.LlmMessage.toolResult("t1", "GetClass", "src1"),
                    ByokLlmClient.LlmMessage.toolResult("t2", "GetTable", "src2"),
                    ByokLlmClient.LlmMessage.user("continue"));
            Map<String, Object> wireBody = ByokLlmClient.buildAnthropicBody("claude-sonnet-5-6", "SYS", wireHistory, fullSet);
            List<?> wireMsgs = (List<?>) wireBody.get("messages");
            check(wireMsgs.size() == 3, "Tool results and follow-up must merge into one user turn, got " + wireMsgs.size());
            List<?> mergedContent = (List<?>) ((Map<?, ?>) wireMsgs.get(2)).get("content");
            check(mergedContent.size() == 3, "Merged user turn must hold two tool_results plus the follow-up text");
            check(Integer.valueOf(16000).equals(wireBody.get("max_tokens")), "Output budget must be 16000");
            check(wireBody.get("system").toString().contains("ephemeral"), "System prompt needs a cache_control breakpoint");
            List<?> wireTools = (List<?>) wireBody.get("tools");
            check(((Map<?, ?>) wireTools.get(wireTools.size() - 1)).containsKey("cache_control"), "Last tool needs a cache_control breakpoint");
            check("zcl_x".equals(AgentOrchestrator.objectKey(Map.of("object_uri", "/sap/bc/adt/oo/classes/ZCL_X?x=1"))),
                    "objectKey must keep the last URI segment, lower-cased, without the query");
            System.out.println("[PASS] Anthropic request shape (cache breakpoints, merged tool_results, objectKey)");

            // Test CustomObjectScanner (Z*/Y* reference hint without false positives)
            String sampleAbap = "CLASS zcl_main DEFINITION.\n  DATA lo TYPE REF TO zcl_helper.\n  DATA lv_x TYPE i VALUE 0. \" ZERO ZONE\n  SELECT * FROM ztbl_orders INTO TABLE @DATA(lt).\nENDCLASS.";
            List<String> detected = CustomObjectScanner.extractCustomObjects(sampleAbap, "ZCL_MAIN", 10);
            check(detected.contains("ZCL_HELPER"), "Should detect ZCL_HELPER");
            check(detected.contains("ZTBL_ORDERS"), "Should detect ZTBL_ORDERS");
            check(!detected.contains("ZCL_MAIN"), "Should exclude self class name");
            check(!detected.contains("ZERO"), "Should ignore common word ZERO");
            String refHint = CustomObjectScanner.buildReferenceHint("GetClass", Map.of("class_name", "ZCL_MAIN"), sampleAbap);
            check(refHint.contains("WhereUsed") && refHint.contains("ZCL_HELPER"), "Should build reference hint");
            System.out.println("[PASS] CustomObjectScanner Z*/Y* reference detection");

            // Structured plan: validation, replan detection, progress
            PlanState ps = new PlanState();
            check("update_plan".equals(PlanState.toolDefinition().name()), "update_plan tool must be defined");
            check(ps.apply(Map.of("steps", List.of(Map.of("title", "Read ZCL_A", "status", "in_progress"), Map.of("title", "Patch ZCL_A")))).startsWith("Plan saved"), "Valid plan must be saved");
            check(ps.apply(Map.of("steps", List.of(Map.of("title", "a", "status", "in_progress"), Map.of("title", "b", "status", "in_progress")))).startsWith("ERROR"), "Two in_progress steps must be refused");
            check(ps.apply(Map.of("steps", List.of(Map.of("title", "a", "status", "bogus")))).startsWith("ERROR"), "Unknown status must be refused");
            check(ps.apply(Map.of("steps", List.of())).startsWith("ERROR"), "Empty plan must be refused");
            check(ps.replanCount() == 0, "Refused updates must not count as replans");
            String rp = ps.apply(Map.of("steps", List.of(Map.of("title", "Read ZCL_A", "status", "done"), Map.of("title", "Re-check ZCL_A", "status", "in_progress")), "replan_reason", "CheckSyntax failed"));
            check(ps.replanCount() == 1 && rp.contains("REPLAN #1: CheckSyntax failed"), "Changed titles with a reason must count as a replan: " + rp);
            check(ps.progressLine().startsWith("1/2 done"), "Progress line: " + ps.progressLine());
            ps.apply(Map.of("steps", List.of(Map.of("title", "Read ZCL_A", "status", "done"), Map.of("title", "Re-check ZCL_A", "status", "done"))));
            check(ps.replanCount() == 1, "A status-only update must not count as a replan");
            System.out.println("[PASS] update_plan validation, replan detection and progress");

            // Verifier verdicts and parent context for sub-agents
            check(AgentOrchestrator.verifierReportsFailure("Object ZCL_A has an error.\nFAIL"), "FAIL verdict must be detected");
            check(!AgentOrchestrator.verifierReportsFailure("All objects active.\nPASS"), "PASS verdict must not be a failure");
            check(!AgentOrchestrator.verifierReportsFailure("no failures found\nPASS"), "Lower-case 'failures' must not count as FAIL");
            String ctx = AgentOrchestrator.buildParentContext(new java.util.LinkedHashSet<>(List.of("/sap/bc/adt/oo/classes/zcl_a")), ps);
            check(ctx.contains("zcl_a") && ctx.contains("[x] Re-check ZCL_A"), "Parent context must list changed objects and the plan: " + ctx);
            Map<String, Object> withCtx = AgentOrchestrator.withParentContext(Map.of("role", "verifier", "task", "Check it"), new java.util.LinkedHashSet<>(), null);
            check(String.valueOf(withCtx.get("task")).startsWith("Check it") && String.valueOf(withCtx.get("task")).contains("[Parent context"), "Spawn task must receive parent context");
            String waitOut = new SubAgentManager(llm, mcp).handleToolCall("wait_for_agents", Map.of("agent_ids", List.of("agent-99")), null, List.of(), null);
            check(waitOut.contains("Unknown agent_id: agent-99"), "wait_for_agents must report unknown ids: " + waitOut);
            System.out.println("[PASS] Verifier verdict parsing, parent context and wait_for_agents");

            // Compaction: bounded transcript and model-summary fallback never blocks
            List<ByokLlmClient.LlmMessage> longHistory = new java.util.ArrayList<>();
            for (int i = 0; i < 40; i++) longHistory.add(ByokLlmClient.LlmMessage.user("message " + i + " " + "x".repeat(500)));
            String tr = ContextCompactor.transcriptOf(longHistory, 4000);
            check(tr.length() <= 4200 && tr.contains("message 39") && !tr.contains("message 0 "), "Transcript must keep the newest lines within budget");
            AgentOrchestrator fallback = new AgentOrchestrator(llm, mcp);
            fallback.restoreConversationHistory(longHistory);
            String fbRes = fallback.compactWithModel(new LlmConfig(LlmProvider.ANTHROPIC, "sk-test", "http://127.0.0.1:1", "claude-test", 8, 2));
            check(fallback.getHistory().size() < longHistory.size() && fallback.getHistory().get(0).text().contains("Compacted earlier conversation"),
                    "Fallback compaction must shrink history: " + fbRes);
            check(ContextCompactor.DEFAULT_AUTO_COMPACT_TOKENS >= 28_000, "Auto-compaction is a soft threshold");
            System.out.println("[PASS] Compaction: bounded transcript and model-summary fallback");

            AtomicInteger subCall = new AtomicInteger();
            HttpServer subServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            String subUrl = "http://127.0.0.1:" + subServer.getAddress().getPort();
            subServer.createContext("/v1/messages", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean isChild = body.contains("Verification Sub-Agent");
                if (isChild) {
                    check(!body.contains("\"name\":\"spawn_agent\""), "Child must not get spawn_agent");
                    check(!body.contains("\"name\":\"CreateClass\""), "Read-only child must not get CreateClass");
                    if (!body.contains("CreateCDS")) {
                        respondJson(ex, "{\"content\":[{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"ListSapTools\",\"input\":{\"category\":\"cds\"}}]}");
                    } else {
                        respondJson(ex, "{\"content\":[{\"type\":\"text\",\"text\":\"VERIFIER PASS: CDS tools verified.\"}]}");
                    }
                    return;
                }
                int step = subCall.incrementAndGet();
                if (step == 1) {
                    respondJson(ex, "{\"content\":[{\"type\":\"tool_use\",\"id\":\"m1\",\"name\":\"spawn_agent\",\"input\":{\"role\":\"verifier\",\"task\":\"Verify CDS tools\",\"readonly\":true}}]}");
                } else if (step == 2) {
                    respondJson(ex, "{\"content\":[{\"type\":\"tool_use\",\"id\":\"m2\",\"name\":\"wait_for_agent\",\"input\":{\"agent_id\":\"agent-1\",\"timeout_seconds\":15}}]}");
                } else if (step == 3) {
                    check(body.contains("VERIFIER PASS"), "Parent must receive verifier report");
                    respondJson(ex, "{\"content\":[{\"type\":\"tool_use\",\"id\":\"m3\",\"name\":\"list_agents\",\"input\":{}}]}");
                } else {
                    check(body.contains("COMPLETED"), "list_agents must show COMPLETED");
                    respondJson(ex, "{\"content\":[{\"type\":\"text\",\"text\":\"Main OK: verifier completed cleanly.\"}]}");
                }
            });
            subServer.start();
            SubAgentManager manager = new SubAgentManager(llm, mcp);
            try {
                AgentOrchestrator parent = new AgentOrchestrator(llm, mcp, manager);
                String subReply = parent.ask(new LlmConfig(LlmProvider.ANTHROPIC, "sk-test", subUrl, "claude-test", 8, 15),
                        "Spawn verifier sub-agent to check CDS tools", null);
                check(parent.getAdvertisedTools().size() == tools.size() + 6,
                        "Expected " + (tools.size() + 6) + " tools (MCP + 5 sub-agent + update_plan), got " + parent.getAdvertisedTools().size());
                check(subReply.contains("Main OK"), "Sub-agent orchestration reply: " + subReply);
                System.out.println("[PASS] Sub-agent spawn/read-only-filter/wait/list end-to-end");
            } finally {
                manager.shutdown();
                subServer.stop(0);
            }

            testSncCaHistoryAndSse();
        } finally {
            server.stop(0);
        }
    }

    private static void testSncCaHistoryAndSse() throws Exception {
        // 1. SapSystemProfile & SapConnectionConfig SNC / CA / mTLS passthrough
        SapSystemProfile prof = new SapSystemProfile(
                "s1", "A4H", "https://sap.example:44300", "100", "00", "DEV", true,
                "C:\\certs\\ca.pem", "C:\\certs\\client.pem", "C:\\certs\\client.key",
                "1", "p:CN=SAP/A4H", "8", "p:CN=DEV", "C:\\sap\\sapcrypto.dll"
        );
        SapSystemProfile round = SapSystemProfile.fromMap(prof.toMap());
        check("C:\\certs\\ca.pem".equals(round.caFile()), "SapSystemProfile caFile round-trip");
        check("p:CN=SAP/A4H".equals(round.sncPartnerName()), "SapSystemProfile sncPartnerName round-trip");
        SapConnectionConfig cfg = new SapConnectionConfig(
                "node", "index.js", prof.url(), prof.client(), prof.sysnr(), prof.user(), "",
                true, prof.tlsVerify(), true, false,
                prof.caFile(), prof.clientCertFile(), prof.clientKeyFile(),
                prof.sncMode(), prof.sncPartnerName(), prof.sncQop(), prof.sncMyName(), prof.sncLib()
        );
        Map<String, String> env = cfg.toEnvironment();
        check("C:\\certs\\ca.pem".equals(env.get("SAP_CA_FILE")), "env SAP_CA_FILE");
        check("1".equals(env.get("SAP_SNC_MODE")), "env SAP_SNC_MODE");
        check("p:CN=SAP/A4H".equals(env.get("SAP_SNC_PARTNERNAME")), "env SAP_SNC_PARTNERNAME");
        check("true".equals(env.get("SAP_TLS_VERIFY")), "env SAP_TLS_VERIFY=true");
        System.out.println("[PASS] SapSystemProfile & SapConnectionConfig SNC/CA/mTLS");

        // 2. ChatHistoryStore persistence round-trip
        java.nio.file.Path tmpDir = java.nio.file.Files.createTempDirectory("abapkit-hist-test-");
        try {
            ChatHistoryStore store = new ChatHistoryStore(tmpDir);
            ChatHistoryStore.SessionRecord rec = new ChatHistoryStore.SessionRecord(
                    "sess-test-1", "Test ABAP chat", 1700000000000L, "Edit",
                    List.of(
                            new ChatHistoryStore.StoredMessage("user", "Hello ABAP", ""),
                            new ChatHistoryStore.StoredMessage("assistant", "Hi there!", "AbapKit AI · test")
                    )
            );
            store.save(rec);
            ChatHistoryStore.SessionRecord loaded = store.load("sess-test-1");
            check(loaded != null && "Test ABAP chat".equals(loaded.title()), "ChatHistoryStore load title");
            check(loaded.messages().size() == 2 && "Hi there!".equals(loaded.messages().get(1).text()), "ChatHistoryStore load messages");
            check(store.listRecent(5).size() == 1, "ChatHistoryStore listRecent");
            store.delete("sess-test-1");
            check(store.listRecent(5).isEmpty(), "ChatHistoryStore delete");
        } finally {
            java.nio.file.Files.deleteIfExists(tmpDir);
        }
        System.out.println("[PASS] ChatHistoryStore persistence round-trip");

        // 3. SSE streaming delta parsing for Anthropic, OpenAI, and Gemini
        check("Hello ".equals(ByokLlmClient.extractSseDelta(LlmProvider.ANTHROPIC,
                "{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello \"}}")),
                "Anthropic SSE delta");
        check("world".equals(ByokLlmClient.extractSseDelta(LlmProvider.OPENAI_COMPATIBLE,
                "{\"choices\":[{\"delta\":{\"content\":\"world\"}}]}")),
                "OpenAI SSE delta");
        check("!".equals(ByokLlmClient.extractSseDelta(LlmProvider.GEMINI,
                "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"!\"}]}}]}")),
                "Gemini SSE delta");
        System.out.println("[PASS] ByokLlmClient SSE delta parsing (Anthropic/OpenAI/Gemini)");

        // 4. AdtProjectScanner workspace auto-discovery
        java.nio.file.Path ws = java.nio.file.Files.createTempDirectory("abapkit-adt-ws-");
        try {
            java.nio.file.Path cacheProj = ws.resolve(".metadata/.plugins/org.eclipse.core.resources.semantic/.cache/A4H_100_dev_en");
            java.nio.file.Files.createDirectories(cacheProj);
            java.nio.file.Files.writeString(cacheProj.resolve(".destination.properties"),
                    "id=A4H_100_dev_en\nsystemId=A4H\nsystemConfiguration=DemoSys\nserver=s4.example.com\nsystemNumber=00\nclient=100\nuser=DEVUSER\nSNCType=0\n",
                    StandardCharsets.UTF_8);
            List<SapSystemProfile> discovered = AdtProjectScanner.scanWorkspace(ws);
            check(discovered.size() == 1, "AdtProjectScanner finds 1 ADT system");
            SapSystemProfile d = discovered.get(0);
            check("adt-A4H_100_dev_en".equals(d.id()), "ADT system id prefix");
            check("https://s4.example.com:44300".equals(d.url()), "ADT derived HTTPS URL: " + d.url());
            check("100".equals(d.client()) && "00".equals(d.sysnr()) && "DEVUSER".equals(d.user()), "ADT fields");
            check(d.displayLabel().contains("A4H") && d.displayLabel().contains("ADT"), "ADT label: " + d.displayLabel());
            // Merging skips duplicates matching host + client + user
            SapSystemProfile existing = new SapSystemProfile("custom-1", "My A4H", "https://s4.example.com:44300", "100", "00", "devuser", true);
            List<SapSystemProfile> merged = AdtProjectScanner.mergeWithSaved(List.of(existing), discovered);
            check(merged.size() == 1 && "custom-1".equals(merged.get(0).id()), "mergeWithSaved deduplicates matching system");
        } finally {
            try (var walk = java.nio.file.Files.walk(ws)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
        System.out.println("[PASS] AdtProjectScanner workspace auto-discovery & dedup");

        // 5. MemoryStore persistence & PermissionPolicy package mismatch warning
        java.nio.file.Path memFile = java.nio.file.Files.createTempFile("abapkit-mem-", ".json");
        try {
            MemoryStore mem = new MemoryStore(memFile);
            mem.setPreferredPackage("$zewm");
            mem.addNote("Always activate after creating includes");
            MemoryStore.MemorySnapshot snap = mem.load();
            check("$ZEWM".equals(snap.preferredPackage()), "MemoryStore preferredPackage uppercased");
            check(snap.notes().size() == 1, "MemoryStore note count");
            check(snap.toSystemPromptBlock().contains("$ZEWM"), "MemoryStore system prompt block");
            String warn = new PermissionPolicy().formatPermissionSummary(
                    "CreateProgram", Map.of("program_name", "ZTEST", "package", "$TMP"), snap.preferredPackage());
            check(warn.contains("PACKAGE MISMATCH") && warn.contains("$ZEWM") && warn.contains("$TMP"),
                    "PermissionPolicy package mismatch warning: " + warn);
            mem.clear();
            check(mem.load().isEmpty(), "MemoryStore clear");
        } finally {
            java.nio.file.Files.deleteIfExists(memFile);
        }
        System.out.println("[PASS] MemoryStore & package mismatch guard");

        // 6. AgentOrchestrator.hasSyntaxErrors detection for self-healing auto-fix loop
        check(AgentOrchestrator.hasSyntaxErrors("CheckSyntax: FAIL (1 error(s), 0 warning(s), 0 info)\n[E] 12:5 — Unknown field"),
                "Detect FAIL syntax summary");
        check(AgentOrchestrator.hasSyntaxErrors("[E] 4:1 — Statement missing period"), "Detect [E] line");
        check(!AgentOrchestrator.hasSyntaxErrors("CheckSyntax: PASS (0 errors, 0 warnings)"), "Do not flag PASS");
        check(!AgentOrchestrator.hasSyntaxErrors("CheckSyntax: WARN (0 error(s), 2 warning(s), 0 info)"), "Do not flag WARN-only");
        System.out.println("[PASS] Self-healing syntax error detection");

        // 7. ContextCompactor
        List<ByokLlmClient.LlmMessage> longHist = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            longHist.add(ByokLlmClient.LlmMessage.user("User turn " + i + " " + "x".repeat(120)));
            longHist.add(ByokLlmClient.LlmMessage.assistant("Assistant reply " + i, List.of()));
        }
        int beforeTok = ContextCompactor.estimateTokens(longHist, "sys");
        List<ByokLlmClient.LlmMessage> compacted = ContextCompactor.compact(longHist, 4);
        int afterTok = ContextCompactor.estimateTokens(compacted, "sys");
        check(compacted.size() == 5 && afterTok < beforeTok, "ContextCompactor shrinks history");
        check(compacted.get(0).text().contains("Compacted earlier conversation"), "Compacted summary header");
        System.out.println("[PASS] ContextCompactor & token estimation");

        // 8. ProjectRulesLoader (ABAPKIT.md + custom slash commands)
        java.nio.file.Path rulesWs = java.nio.file.Files.createTempDirectory("abapkit-rules-");
        try {
            java.nio.file.Files.writeString(rulesWs.resolve("ABAPKIT.md"), "Always use ZCL_AK_* prefix", StandardCharsets.UTF_8);
            java.nio.file.Path cmdDir = rulesWs.resolve(".abapkit/commands");
            java.nio.file.Files.createDirectories(cmdDir);
            java.nio.file.Files.writeString(cmdDir.resolve("rapcheck.md"), "Verify Clean Core RAP stack", StandardCharsets.UTF_8);
            String rules = ProjectRulesLoader.loadRules(rulesWs);
            check(rules.contains("ZCL_AK_*"), "ProjectRulesLoader loads ABAPKIT.md");
            var cmds = ProjectRulesLoader.loadCustomCommands(rulesWs);
            check("Verify Clean Core RAP stack".equals(cmds.get("rapcheck")), "ProjectRulesLoader loads custom command");
        } finally {
            try (var walk = java.nio.file.Files.walk(rulesWs)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
        System.out.println("[PASS] ProjectRulesLoader (ABAPKIT.md + custom commands)");

        // 9. CheckpointStore, SessionTelemetry, LocalWorkspaceTools
        java.nio.file.Path cpDir = java.nio.file.Files.createTempDirectory("abapkit-cp-");
        java.nio.file.Path wsDir = java.nio.file.Files.createTempDirectory("abapkit-lws-");
        try {
            CheckpointStore cpStore = new CheckpointStore(cpDir);
            CheckpointStore.Checkpoint cp = cpStore.saveSnapshot("CLAS", "ZCL_DEMO", "PatchClassSource", "CLASS zcl_demo DEFINITION.\nENDCLASS.");
            check(cpStore.load(cp.id()) != null && cpStore.formatList(5).contains("ZCL_DEMO"), "CheckpointStore save/load/format");

            SessionTelemetry tel = new SessionTelemetry();
            tel.recordTurn(500, 120, 1200);
            tel.recordToolCall("SearchObject", false);
            check(tel.totalTokensEst() == 620 && tel.formatSummary(500).contains("SearchObject: 1"), "SessionTelemetry tracking");

            String saveRes = LocalWorkspaceTools.handleToolCall(wsDir, "LocalEditFile", Map.of("path", "src/zdemo.abap", "content", "REPORT zdemo."));
            check(saveRes.contains("Saved local file"), "LocalEditFile saves");
            check(LocalWorkspaceTools.handleToolCall(wsDir, "LocalReadFile", Map.of("path", "src/zdemo.abap")).contains("REPORT zdemo."), "LocalReadFile reads");
            check(LocalWorkspaceTools.handleToolCall(wsDir, "LocalSearchText", Map.of("query", "zdemo")).contains("src/zdemo.abap:1"), "LocalSearchText finds");
            check(LocalWorkspaceTools.handleToolCall(wsDir, "LocalReadFile", Map.of("path", "../escape.txt")).startsWith("ERROR:"), "Path traversal blocked");
        } finally {
            for (var d : new java.nio.file.Path[]{cpDir, wsDir}) {
                try (var walk = java.nio.file.Files.walk(d)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { java.nio.file.Files.deleteIfExists(p); } catch (IOException ignored) {}
                    });
                }
            }
        }
        System.out.println("[PASS] CheckpointStore, SessionTelemetry, LocalWorkspaceTools");

        // 10. SystemSafetyPolicy, PlanChecklistParser, HookRunner
        java.nio.file.Path polFile = java.nio.file.Files.createTempFile("abapkit-pol-", ".json");
        java.nio.file.Path hookWs = java.nio.file.Files.createTempDirectory("abapkit-hook-");
        try {
            SystemSafetyPolicy pol = new SystemSafetyPolicy(polFile);
            SapSystemProfile prd = new SapSystemProfile("prd1", "PRD P01", "https://prd.example:44300", "100", "00", "DEV", true);
            SapSystemProfile qas = new SapSystemProfile("qas1", "QAS Q01", "https://qas.example:44300", "100", "00", "DEV", true);
            SapSystemProfile dev = new SapSystemProfile("dev1", "A4H DEV", "https://dev.example:44300", "100", "00", "DEV", true);
            check(pol.clampMode(prd, ChatMode.AGENT_AUTO) == ChatMode.ASK, "PRD clamped to ASK");
            check(pol.clampMode(qas, ChatMode.EDIT_CONFIRM) == ChatMode.ASK, "QAS clamped to ASK");
            check(pol.clampMode(dev, ChatMode.AGENT_AUTO) == ChatMode.AGENT_AUTO, "DEV allows AGENT");

            var items = PlanChecklistParser.extractItems("1. **Create CDS**\n2. Create BDEF\n- [x] Done step\n- [/] Active step", 10);
            check(items.size() == 4 && items.get(2).done() && items.get(3).inProgress(), "PlanChecklistParser parses numbered + checkbox items");

            java.nio.file.Path hookDir = hookWs.resolve(".abapkit");
            java.nio.file.Files.createDirectories(hookDir);
            java.nio.file.Files.writeString(hookDir.resolve("hooks.json"), "{\"preActivate\":\"echo HOOK_OK\"}", StandardCharsets.UTF_8);
            String hookOut = HookRunner.runHook(hookWs, "preActivate", "ActivateObjects");
            check(hookOut.contains("exit=0") && hookOut.contains("HOOK_OK"), "HookRunner executes preActivate: " + hookOut);
        } finally {
            java.nio.file.Files.deleteIfExists(polFile);
            try (var walk = java.nio.file.Files.walk(hookWs)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
        System.out.println("[PASS] SystemSafetyPolicy, PlanChecklistParser, HookRunner");
    }

    private static void testStudioParityFeatures() throws Exception {
        check(ModelCatalogService.detectFromApiKey("xai-abc").baseUrl().contains("api.x.ai"), "Detect xAI");
        check(ModelCatalogService.providerPresets().size() >= 9, "9 BYOK provider presets");
        check(ModelCatalogService.estimateContextWindow("gemini-2.5-flash") == 1_000_000, "Gemini 2.5 context window");
        String[] think = ByokLlmClient.parseInlineThinkTags("<think>plan first</think>\nDone.");
        check("Done.".equals(think[0]) && "plan first".equals(think[1]), "parseInlineThinkTags");
        @SuppressWarnings("unchecked")
        Map<String, Object> cleanSchema = (Map<String, Object>) ByokLlmClient.sanitizeGeminiSchema(
                Map.of("type", List.of("string", "null"), "$defs", Map.of(), "title", "x"));
        check("string".equals(cleanSchema.get("type")) && Boolean.TRUE.equals(cleanSchema.get("nullable")), "Nullable union schema");
        // Verify property names matching JSON Schema metadata keywords ("title", "pattern", "default") are preserved!
        @SuppressWarnings("unchecked")
        Map<String, Object> planCleaned = (Map<String, Object>) ByokLlmClient.sanitizeGeminiSchema(
                Map.of("type", "object", "title", "RootMeta",
                        "properties", Map.of(
                                "title", Map.of("type", "string", "title", "InnerMeta"),
                                "pattern", Map.of("type", "string"),
                                "default", Map.of("type", "string")),
                        "required", List.of("title", "pattern", "missing_prop")));
        check(!planCleaned.containsKey("title"), "Metadata title stripped at schema root");
        @SuppressWarnings("unchecked")
        Map<String, Object> planProps = (Map<String, Object>) planCleaned.get("properties");
        check(planProps.containsKey("title") && planProps.containsKey("pattern") && planProps.containsKey("default"),
                "Parameter names title/pattern/default preserved inside properties map");
        @SuppressWarnings("unchecked")
        List<String> validReq = (List<String>) planCleaned.get("required");
        check(validReq.size() == 2 && validReq.contains("title") && validReq.contains("pattern") && !validReq.contains("missing_prop"),
                "required[] filtered to defined properties");
        // Validate EVERY local + PlanState + SubAgent tool schema passes Gemini property/required check
        List<McpTool> allLocalAndMeta = new java.util.ArrayList<>(LocalWorkspaceTools.toolDefinitions());
        allLocalAndMeta.add(PlanState.toolDefinition());
        allLocalAndMeta.addAll(SubAgentManager.subAgentToolDefinitions());
        for (McpTool t : allLocalAndMeta) {
            @SuppressWarnings("unchecked")
            Map<String, Object> s = (Map<String, Object>) ByokLlmClient.sanitizeGeminiSchema(t.inputSchema());
            verifyGeminiRequiredDefined(t.name(), s);
        }

        PermissionPolicy pol = new PermissionPolicy();
        check(pol.evaluate(ChatMode.PLAN, "LocalEditFile") == Decision.DENY, "PLAN denies edits");
        check(pol.evaluate(ChatMode.PLAN, "CreatePlan") == Decision.ALLOW, "PLAN allows CreatePlan");
        check(pol.evaluate(ChatMode.PLAN, "AskQuestions") == Decision.ALLOW, "PLAN allows AskQuestions");
        check(pol.evaluate(ChatMode.AGENT_AUTO, "LocalRunCommand") == Decision.ASK_USER, "LocalRunCommand asks in AGENT");
        pol.allowAlways("CreateDomain");
        check(pol.evaluate(ChatMode.EDIT_CONFIRM, "CreateDomain") == Decision.ALLOW, "ALLOW_ALWAYS works");

        java.nio.file.Path ws = java.nio.file.Files.createTempDirectory("abapkit-ec-studio-");
        java.nio.file.Path expDir = java.nio.file.Files.createTempDirectory("abapkit-ec-exp-");
        java.nio.file.Path impWs = java.nio.file.Files.createTempDirectory("abapkit-ec-imp-");
        try {
            java.nio.file.Path f = ws.resolve("demo.txt");
            java.nio.file.Files.writeString(f, "line1\nline2\nline3", StandardCharsets.UTF_8);
            var cm = new com.abapkit.core.ChangeManager();
            var chg = cm.record(f, ws, com.abapkit.core.ChangeManager.Kind.MODIFY,
                    "line1\nline2\nline3", "line1\nLINE_TWO\nline3", "t1", false, "edit");
            check(cm.pendingCount() == 1 && cm.apply(chg.id), "ChangeManager apply");
            check(cm.revertTurn("t1") == 1 && java.nio.file.Files.readString(f, StandardCharsets.UTF_8).contains("line2"), "Revert turn");
            check(LocalWorkspaceTools.toolDefinitions().size() >= 20, "20+ local/studio tools");

            java.nio.file.Files.createDirectories(ws.resolve(".abapkit/skills/bare-skill"));
            com.abapkit.core.CustomizationsManager.scaffoldAgent(ws, "My Agent", "Plan");
            com.abapkit.core.CustomizationsManager.scaffoldPrompt(ws, "Deploy");
            com.abapkit.core.CustomizationsManager.scaffoldSkill(ws.resolve(".abapkit/skills/good"), "good", "Good skill");
            var snap = com.abapkit.core.CustomizationsManager.loadWorkspace(ws);
            check(snap.agents().stream().anyMatch(a -> "My Agent".equals(a.name())), "Custom agent loaded");
            check(snap.skills().stream().anyMatch(s -> "bare-skill".equals(s.name()) && s.missingSkillMd()), "Bare skill warning detected");
            var ag = snap.agents().stream().filter(a -> "My Agent".equals(a.name())).findFirst().orElseThrow();
            check(com.abapkit.core.CustomizationsManager.exportAgentPackage(ws, expDir, ag).size() >= 2, "Export agent package");
            check(com.abapkit.core.CustomizationsManager.importAgentPackage(expDir, impWs) >= 2, "Import agent package");

            var spec = com.abapkit.core.WorkflowSvgRenderer.fromTrace("Demo Trace", List.of(
                    new com.abapkit.core.WorkflowSvgRenderer.TraceEvent(1L, "prompt", "User", 0, "hi"),
                    new com.abapkit.core.WorkflowSvgRenderer.TraceEvent(2L, "tool_call", "SearchObject", 200, "Z*")
            ));
            String svg = com.abapkit.core.WorkflowSvgRenderer.renderSvg(spec);
            check(svg.startsWith("<svg ") && svg.contains("SearchObject"), "SVG workflow rendered");

            // McpFeatureCatalog + Config Policy env + Gui*/Config* permission guards
            check(com.abapkit.core.McpFeatureCatalog.families().size() >= 12, "12+ MCP feature families");
            check(com.abapkit.core.McpFeatureCatalog.formatOverview("trace").contains("GetSt05TraceState"), "Catalog lists ST05 tool");
            check(com.abapkit.core.McpFeatureCatalog.errorRecoveryHint("[locked HTTP 423] Locked").contains("ReleaseLock"), "Recovery hint for locked");
            check(com.abapkit.core.McpFeatureCatalog.errorRecoveryHint("[auth HTTP 401] Denied").contains("authorization"), "Recovery hint for auth");
            SapConnectionConfig polCfg = new SapConnectionConfig("node", "index.js", "https://dev:44300", "100", "00", "DEV", "",
                    true, true, true, false, "", "", "", "", "", "", "", "", "C:\\cfg\\policy.json");
            check("C:\\cfg\\policy.json".equals(polCfg.toEnvironment().get("ABAPKIT_CONFIG_POLICY")), "ABAPKIT_CONFIG_POLICY passed");
            check(pol.evaluate(ChatMode.ASK, "GuiBridgeStatus") == Decision.ALLOW, "Read-only GuiBridgeStatus allowed in ASK");
            check(pol.evaluate(ChatMode.ASK, "GuiFillForm") == Decision.DENY, "GuiFillForm denied in ASK");
            check(pol.evaluate(ChatMode.ASK, "ConfigGetPolicyStatus") == Decision.ALLOW, "ConfigGetPolicyStatus allowed in ASK");
            check(pol.evaluate(ChatMode.ASK, "ConfigStartRun") == Decision.DENY, "ConfigStartRun denied in ASK");
            check(pol.evaluate(ChatMode.ASK, "CleanupInactiveObjects") == Decision.DENY, "CleanupInactiveObjects denied in ASK");
        } finally {
            for (var d : new java.nio.file.Path[]{ws, expDir, impWs}) {
                try (var walk = java.nio.file.Files.walk(d)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { java.nio.file.Files.deleteIfExists(p); } catch (IOException ignored) {}
                    });
                }
            }
        }
        System.out.println("[PASS] Studio Parity (Customizations, ChangeManager, SVG, Refs, Hooks, Memory CRUD, Diagnostics)");
    }

    private static void verifyGeminiRequiredDefined(String path, Map<?, ?> schema) {
        if (schema == null) return;
        Object reqObj = schema.get("required");
        Object propsObj = schema.get("properties");
        if (reqObj instanceof List<?> reqList) {
            Map<?, ?> props = propsObj instanceof Map<?, ?> pm ? pm : Map.of();
            for (Object r : reqList) {
                check(props.containsKey(String.valueOf(r)), path + ": required '" + r + "' missing from properties");
            }
        }
        if (propsObj instanceof Map<?, ?> props) {
            for (Map.Entry<?, ?> e : props.entrySet()) {
                if (e.getValue() instanceof Map<?, ?> child) verifyGeminiRequiredDefined(path + "." + e.getKey(), child);
            }
        }
        if (schema.get("items") instanceof Map<?, ?> items) {
            verifyGeminiRequiredDefined(path + "[]", items);
        }
    }

    private static void respondJson(com.sun.net.httpserver.HttpExchange ex, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }
}
