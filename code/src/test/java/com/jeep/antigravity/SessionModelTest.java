package com.jeep.antigravity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.Collections;

/** Per-conversation model and thinking level isolation, persistence, and event sync. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class SessionModelTest {
    private static void idle() {
        ShadowLooper.idleMainLooper(500, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private static MainActivity setupApp() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        a.agent.applyConfig(new JSONObject(
                "{\"models\":[\"gemini-4-neon\",\"gemini-4-carbon\",\"claude-opus-5-5\",\"gemini-pro-orchestrator-neon\"],"
                        + "\"defaultModel\":\"gemini-4-neon\",\"efforts\":[\"low\",\"medium\",\"high\",\"xhigh\"],\"effort\":\"high\","
                        + "\"permissionModes\":[\"default\",\"plan\"],"
                        + "\"claudeModels\":["
                        + "{\"value\":\"gemini-4-neon\",\"displayName\":\"Gemini Neon\",\"description\":\"Gemini Neon · Google\",\"provider\":\"Google\",\"efforts\":[\"low\",\"medium\",\"high\",\"xhigh\"]},"
                        + "{\"value\":\"gemini-4-carbon\",\"displayName\":\"Gemini Carbon\",\"description\":\"Gemini Carbon · Google\",\"provider\":\"Google\",\"efforts\":[\"low\",\"medium\",\"high\"]},"
                        + "{\"value\":\"claude-opus-5-5\",\"displayName\":\"Claude Opus 5.5\",\"description\":\"Claude Opus 5.5 · Anthropic\",\"provider\":\"Anthropic\",\"efforts\":[\"low\",\"medium\",\"high\"]},"
                        + "{\"value\":\"gemini-pro-orchestrator-neon\",\"displayName\":\"Orchestrator (Neon)\",\"description\":\"Orchestrator (Neon) · Google\",\"provider\":\"Google\",\"efforts\":[]}"
                        + "]}"));
        idle();
        return a;
    }

    @Test public void switchingModelInOneConversationDoesNotChangeOtherConversations() throws Exception {
        MainActivity a = setupApp();

        // Conversation A starts on Gemini Carbon medium and becomes an existing session.
        Chat chatA = a.newChat();
        a.switchTo(chatA);
        a.pickers.pickModel(chatA, "gemini-4-carbon");
        a.pickers.pickEffort(chatA, "medium");
        assertEquals("Gemini Carbon 中等", a.pickers.modelLabel());

        chatA.sessionId = "sid-a";
        a.bySession.put("sid-a", chatA.key);
        a.agent.saveSessionModel("sid-a", chatA.pickedModel, chatA.pickedEffort);

        // New conversation B picks Gemini Neon xhigh (updates new-chat default, not chatA).
        Chat chatB = a.newChat();
        a.switchTo(chatB);
        a.pickers.pickModel(chatB, "gemini-4-neon");
        a.pickers.pickEffort(chatB, "xhigh");
        assertEquals("Gemini Neon 超高", a.pickers.modelLabel());

        // Switching back to A must still show and hold Gemini Carbon medium.
        a.switchTo(chatA);
        assertEquals("gemini-4-carbon", chatA.pickedModel);
        assertEquals("medium", chatA.pickedEffort);
        assertEquals("Gemini Carbon 中等", a.pickers.modelLabel());

        // Changing A's model now (existing session) must not overwrite global default or chatB.
        a.pickers.pickModel(chatA, "claude-opus-5-5");
        a.pickers.pickEffort(chatA, "low");
        assertEquals("Claude Opus 5.5 低", a.pickers.modelLabel());
        assertEquals("gemini-4-neon", a.agent.model);
        assertEquals("xhigh", a.agent.effort);

        a.switchTo(chatB);
        assertEquals("gemini-4-neon", chatB.pickedModel);
        assertEquals("xhigh", chatB.pickedEffort);
        assertEquals("Gemini Neon 超高", a.pickers.modelLabel());
    }

    @Test public void incompatibleEffortIsClearedOnlyForTargetConversation() throws Exception {
        MainActivity a = setupApp();

        Chat chatA = a.newChat();
        chatA.sessionId = "sid-xhigh";
        chatA.pickedModel = "gemini-4-neon";
        chatA.pickedEffort = "xhigh";

        Chat chatB = a.newChat();
        chatB.sessionId = "sid-switch";
        chatB.pickedModel = "gemini-4-neon";
        chatB.pickedEffort = "xhigh";

        // Switching chatB to Claude Opus 5.5 (no xhigh) clears chatB's effort, not chatA's.
        a.switchTo(chatB);
        a.pickers.pickModel(chatB, "claude-opus-5-5");
        assertEquals("claude-opus-5-5", chatB.pickedModel);
        assertEquals("", chatB.pickedEffort);
        assertEquals("xhigh", chatA.pickedEffort);

        // Switching chatB to Orchestrator (no efforts) shows no thinking suffix.
        a.pickers.pickModel(chatB, "gemini-pro-orchestrator-neon");
        assertEquals("", chatB.pickedEffort);
        assertEquals("Orchestrator (Neon)", a.pickers.modelLabel());
    }

    @Test public void sessionModelsPersistAndRestoreAndRespectUserOverride() throws Exception {
        MainActivity a = setupApp();

        // Turn init locks in resolved model and saves it per session.
        Chat chat1 = a.newChat();
        chat1.pickedModel = "";
        chat1.pickedEffort = "";
        a.switchTo(chat1);
        a.events(Collections.singletonList(new JSONObject()
                .put("chat", chat1.key)
                .put("kind", "cc")
                .put("data", new JSONObject("{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"sid-persist\",\"model\":\"gemini-4-carbon-high\"}"))));
        idle();
        assertEquals("gemini-4-carbon", chat1.pickedModel);
        assertEquals("high", chat1.pickedEffort);
        assertEquals("Gemini Carbon 高", a.pickers.modelLabel());

        // Cold reopen of sid-persist restores its saved model even if global default changed.
        a.agent.model = "gemini-4-neon";
        a.agent.effort = "xhigh";
        Chat reopened = new Chat("sid-persist");
        reopened.sessionId = "sid-persist";
        assertTrue(a.agent.restoreSessionModel(reopened));
        assertEquals("gemini-4-carbon", reopened.pickedModel);
        assertEquals("high", reopened.pickedEffort);

        // Legacy session without saved model gets populated from bridge 'model' event.
        Chat legacy = new Chat("sid-legacy");
        legacy.sessionId = "sid-legacy";
        assertFalse(a.agent.restoreSessionModel(legacy));
        assertNull(legacy.pickedModel);
        a.chats.put(legacy.key, legacy);
        a.bySession.put("sid-legacy", legacy.key);
        a.switchTo(legacy);
        a.events(Collections.singletonList(new JSONObject()
                .put("chat", legacy.key)
                .put("kind", "model")
                .put("data", new JSONObject("{\"session_id\":\"sid-legacy\",\"model\":\"claude-opus-5-5-medium\"}"))));
        idle();
        assertEquals("claude-opus-5-5", legacy.pickedModel);
        assertEquals("medium", legacy.pickedEffort);
        assertEquals("Claude Opus 5.5 中等", a.pickers.modelLabel());

        // Explicit user pick is not overwritten by a subsequent bridge 'model' event.
        a.pickers.pickModel(legacy, "gemini-4-neon");
        a.pickers.pickEffort(legacy, "low");
        a.events(Collections.singletonList(new JSONObject()
                .put("chat", legacy.key)
                .put("kind", "model")
                .put("data", new JSONObject("{\"session_id\":\"sid-legacy\",\"model\":\"claude-opus-5-5-medium\"}"))));
        idle();
        assertEquals("gemini-4-neon", legacy.pickedModel);
        assertEquals("low", legacy.pickedEffort);

        // Deleting a session drops its saved model entry.
        a.drop(legacy.key, "sid-legacy");
        Chat afterDrop = new Chat("sid-legacy");
        afterDrop.sessionId = "sid-legacy";
        assertFalse(a.agent.restoreSessionModel(afterDrop));
    }

    @Test public void slashModelAndEffortOnlyAffectCurrentConversation() throws Exception {
        MainActivity a = setupApp();

        Chat chatA = a.newChat();
        chatA.sessionId = "sid-slash-a";
        chatA.pickedModel = "gemini-4-carbon";
        chatA.pickedEffort = "medium";

        Chat chatB = a.newChat();
        chatB.sessionId = "sid-slash-b";
        chatB.pickedModel = "gemini-4-neon";
        chatB.pickedEffort = "high";

        a.switchTo(chatB);
        assertTrue(a.slash.localCommand("/model claude-opus-5-5"));
        assertTrue(a.slash.localCommand("/effort low"));
        assertEquals("claude-opus-5-5", chatB.pickedModel);
        assertEquals("low", chatB.pickedEffort);

        assertEquals("gemini-4-carbon", chatA.pickedModel);
        assertEquals("medium", chatA.pickedEffort);
    }
}
