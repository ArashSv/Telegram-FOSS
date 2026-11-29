package org.telegram.tgnet.rest.e2ee;

import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Test;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.rest.RestChatIndex;
import org.telegram.tgnet.rest.TlJsonMapper;
import org.telegram.tgnet.rest.XoTestEnv;

import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * T87 — regression pins for the "secret chat shows only a lock instead of
 * chat content" field report and its two client-side root causes:
 *
 * <ol>
 *   <li>SILENT PADLOCK WALL: a failed history fetch left the empty view
 *       (four padlocks) on screen forever — ChatActivity now hides it while
 *       a load is unfinished (same contract as MTProto encrypted chats) and
 *       answers loadingMessagesFailed with bounded retries + an honest
 *       bulletin. UI logic — not JVM-testable; the failure ladder ships a
 *       structured "secret.history.fail" diagnostic instead.</li>
 *   <li>POISONED ROWS: a parse-time decrypt failure overwrote the row text
 *       with the literal "🔒" and persisted it — storage reloads never
 *       re-parse, so the poison was permanent. The row now RETAINS its
 *       envelope (params xoS1Env + the xoS1Locked marker) and the
 *       MessageObject heal re-runs the decrypt from it on every reload.
 *       These tests pin the retention, the piggyback transport of the
 *       retained params through storage round-trips, and the heal.</li>
 * </ol>
 */
public class XoT87RegressionTest {

    private static final long CHAT_ID = 5151L;      // planted secret chat
    private static final long PEER_ID = 10071L;
    private static final long SELF_ID = 10005L;

    @BeforeClass
    public static void init() throws Exception {
        XoTestEnv.init();
        boolean needsFilesDir = false;
        try {
            needsFilesDir = org.telegram.messenger.ApplicationLoader.applicationContext == null
                    || org.telegram.messenger.ApplicationLoader.applicationContext.getFilesDir() == null;
        } catch (Throwable t) {
            needsFilesDir = true;
        }
        if (needsFilesDir) {
            File tmp = Files.createTempDirectory("xot87").toFile();
            // T88: capture the base and delegate getSharedPreferences EXPLICITLY
            // — on the JVM stub jar ContextWrapper does NOT delegate (methods
            // return defaults), so a bare wrapper swallowed the XoTestEnv fake
            // and RestFileBridge's static metaPrefs initialized to null (NPE
            // in later test classes touching noteFileMeta).
            final android.content.Context prior =
                    org.telegram.messenger.ApplicationLoader.applicationContext;
            org.telegram.messenger.ApplicationLoader.applicationContext =
                    new android.content.ContextWrapper(prior) {
                        @Override
                        public File getFilesDir() {
                            return tmp;
                        }

                        @Override
                        public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
                            return prior.getSharedPreferences(name, mode);
                        }
                    };
        }
        // plant the secret chat exactly like chats/list.php answers (the
        // parse path's secretChat gate consults the index for -dialogId)
        org.json.JSONArray arr = new org.json.JSONArray();
        JSONObject chat = new JSONObject();
        chat.put("id", CHAT_ID);
        chat.put("type", "secret");
        chat.put("mode", "secret");
        JSONObject peer = new JSONObject();
        peer.put("id", PEER_ID);
        peer.put("display_name", "Peer87");
        peer.put("username", "peer87");
        chat.put("peer", peer);
        arr.put(chat);
        RestChatIndex.getInstance(0).scanChats(arr);
        // the own-row heal path compares from_id against the env's self id;
        // UserConfig defaults to 0 which trips healXosc1Row's senderId==0 gate
        org.telegram.messenger.UserConfig.getInstance(0).clientUserId = SELF_ID;
    }

    /** A well-shaped XOSC1 envelope the test env can never open (no identity). */
    private static String undecryptableEnvelope() {
        return XoSecretEnvelope.PREFIX + "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789+/==";
    }

    private static JSONObject secretRow(long id, long senderId, String content) throws Exception {
        JSONObject msg = new JSONObject();
        msg.put("id", id);
        msg.put("chat_id", CHAT_ID);
        msg.put("sender_id", senderId);
        msg.put("content", content);
        msg.put("media", JSONObject.NULL);
        msg.put("reply_to_id", JSONObject.NULL);
        msg.put("edited_at", JSONObject.NULL);
        msg.put("deleted_at", JSONObject.NULL);
        msg.put("date", 1795000000);
        msg.put("group_id", JSONObject.NULL);
        msg.put("fwd", JSONObject.NULL);
        return msg;
    }

    // ------------------------------------------------- 1. parse-time poison retention

    @Test
    public void parsePoison_retainsEnvelopeAndMarker() throws Exception {
        String env = undecryptableEnvelope();
        JSONObject msg = secretRow(9001L, PEER_ID, env);
        TLRPC.TL_message m = TlJsonMapper.parseMessage(0, msg, -CHAT_ID, false, PEER_ID, SELF_ID);
        assertTrue("the row must render as the honest lock, never plaintext",
                "🔒".equals(m.message));
        assertNotNull("the poison must be curable — params retained", m.params);
        assertEquals("1", m.params.get("xoS1Locked"));
        assertEquals("the envelope itself is the recovery source",
                env, m.params.get("xoS1Env"));
        // the T82 predicate marker still plants (forward/edit guards keep working)
        assertEquals("1", m.params.get("xoEncFile"));
    }

    @Test
    public void parseSuccess_leavesNoPoisonMarker() throws Exception {
        // own echo renders from the sent-inner cache — a healthy row must
        // carry NO xoS1Locked marker (the heal would be a no-op anyway)
        XoSecret.getInstance(0).noteSentInner(9002L,
                new JSONObject().put("t", "t").put("x", "سلام مستقیم").toString());
        JSONObject msg = secretRow(9002L, SELF_ID,
                XoSecretEnvelope.PREFIX + " healthy-envelope-content-here====");
        TLRPC.TL_message m = TlJsonMapper.parseMessage(0, msg, -CHAT_ID, false, PEER_ID, SELF_ID);
        assertEquals("سلام مستقیم", m.message);
        assertFalse(m.params != null && m.params.containsKey("xoS1Locked"));
    }

    // ------------------------------------------------- 2. the retained envelope heals

    @Test
    public void heal_fromRetainedEnvelope_restoresTextAndClearsMarker() throws Exception {
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = 9003;
        m.message = "🔒";
        m.params = new HashMap<>();
        m.params.put("xoS1Env", undecryptableEnvelope());
        m.params.put("xoS1Locked", "1");
        // production rows always carry from_id/peer_id (parseMessage plants
        // them); healXosc1Row reads them to route own-row vs peer-row decrypt
        m.from_id = new TLRPC.TL_peerUser();
        ((TLRPC.TL_peerUser) m.from_id).user_id =
                org.telegram.messenger.UserConfig.getInstance(0).clientUserId; // own row
        m.peer_id = new TLRPC.TL_peerChat();
        ((TLRPC.TL_peerChat) m.peer_id).chat_id = CHAT_ID;
        // own row: the heal renders from the sent-inner cache (no ECIES needed)
        XoSecret.getInstance(0).noteSentInner(9003L,
                new JSONObject().put("t", "t").put("x", "بازیابی شد").toString());

        assertTrue(TlJsonMapper.healXosc1Row(0, m));
        assertEquals("بازیابی شد", m.message);
        assertFalse("the marker must clear so the heal stays one-shot",
                m.params.containsKey("xoS1Locked"));
        assertEquals("the envelope stays (the piggyback keeps it addressable)",
                undecryptableEnvelope(), m.params.get("xoS1Env"));
    }

    @Test
    public void heal_mediaEnvelope_registersKeysAndRebuildsMedia() throws Exception {
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = 9004;
        m.date = 1795000000;
        m.message = "🔒";
        m.params = new HashMap<>();
        m.params.put("xoS1Env", undecryptableEnvelope());
        m.params.put("xoS1Locked", "1");
        m.from_id = new TLRPC.TL_peerUser();
        ((TLRPC.TL_peerUser) m.from_id).user_id =
                org.telegram.messenger.UserConfig.getInstance(0).clientUserId; // own row
        m.peer_id = new TLRPC.TL_peerChat();
        ((TLRPC.TL_peerChat) m.peer_id).chat_id = CHAT_ID;
        m.media = new TLRPC.TL_messageMediaDocument();
        TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = 444;
        doc.mime_type = "application/octet-stream";
        doc.size = 4096 + 16;
        ((TLRPC.TL_messageMediaDocument) m.media).document = doc;

        // media inner (type "m") with the file key INSIDE (XOSC1 shape)
        org.json.JSONObject inner = new org.json.JSONObject();
        inner.put("t", "m");
        inner.put("fk", XoSecretEnvelope.b64Encode(new byte[32]));
        inner.put("tf", 445L);
        inner.put("tk", XoSecretEnvelope.b64Encode(new byte[32]));
        inner.put("pl", 4096);
        inner.put("cs", 131072);
        inner.put("mi", "video/mp4");
        inner.put("na", "clip.mp4");
        inner.put("cap", "the caption");
        XoSecret.getInstance(0).noteSentInner(9004L, inner.toString());

        assertTrue(TlJsonMapper.healXosc1Row(0, m));
        assertEquals("the caption", m.message);
        assertFalse(m.params.containsKey("xoS1Locked"));
        // keys registered → the download decrypt gate can open the blob
        assertNotNull(XoSecret.getInstance(0).mediaKeysFor(444L));
        assertNotNull(XoSecret.getInstance(0).mediaKeysFor(445L));
        // media rebuilt from the envelope meta (never the opaque octet-stream)
        TLRPC.TL_messageMediaDocument media = (TLRPC.TL_messageMediaDocument) m.media;
        assertTrue(media.document instanceof TLRPC.TL_document);
        assertEquals("video/mp4", ((TLRPC.TL_document) media.document).mime_type);
    }

    @Test
    public void heal_gates_noMarker_garbageEnvelope_undecryptablePeer() {
        // no params at all — a plain reloaded row
        TLRPC.TL_message plain = new TLRPC.TL_message();
        plain.id = 9005;
        assertFalse(TlJsonMapper.healXosc1Row(0, plain));

        // marker without a usable envelope
        TLRPC.TL_message garbage = new TLRPC.TL_message();
        garbage.id = 9006;
        garbage.message = "🔒";
        garbage.params = new HashMap<>();
        garbage.params.put("xoS1Env", "not-an-envelope");
        garbage.params.put("xoS1Locked", "1");
        assertFalse(TlJsonMapper.healXosc1Row(0, garbage));
        assertEquals("🔒", garbage.message);

        // peer row with an envelope-shaped string the store can never open
        // (no identity registered in the test env): honest 🔒 stays
        TLRPC.TL_message peerRow = new TLRPC.TL_message();
        peerRow.id = 9007;
        peerRow.message = "🔒";
        peerRow.params = new HashMap<>();
        peerRow.params.put("xoS1Env", undecryptableEnvelope());
        peerRow.params.put("xoS1Locked", "1");
        peerRow.from_id = new TLRPC.TL_peerUser();
        ((TLRPC.TL_peerUser) peerRow.from_id).user_id = PEER_ID;
        peerRow.peer_id = new TLRPC.TL_peerChat();
        ((TLRPC.TL_peerChat) peerRow.peer_id).chat_id = CHAT_ID;
        assertFalse("undecryptable → no mutation, no crash", TlJsonMapper.healXosc1Row(0, peerRow));
        assertEquals("🔒", peerRow.message);
        assertTrue("the envelope stays for a later heal", peerRow.params.containsKey("xoS1Env"));
    }

    // ------------------------------------------------- 3. the piggyback carries the retention

    @Test
    public void piggyback_xoS1RetentionParams_roundTrip() {
        HashMap<String, String> params = new HashMap<>();
        params.put("xoS1Env", undecryptableEnvelope());
        params.put("xoS1Locked", "1");
        params.put("xoEncFile", "1");

        String encoded = TLRPC.Message.encodeParamsPiggyback(params, " ");
        assertTrue("the retention must ride the self-describing piggyback",
                encoded.startsWith("||"));

        TLRPC.Message.Piggyback pb = TLRPC.Message.decodeParamsPiggyback(encoded, null);
        // the T85b trim contract (CI run 175): the trailing path normalizes
        // to "" — an untrimmed blank would read as a real attach path
        assertEquals("", pb.attachPath);
        assertEquals(undecryptableEnvelope(), pb.params.get("xoS1Env"));
        assertEquals("1", pb.params.get("xoS1Locked"));
        assertEquals("1", pb.params.get("xoEncFile"));
    }

    @Test
    public void piggyback_blankString_stillPassesThroughAfterT87() {
        // every row (media or text) carries one trailing string; a blank
        // decodes harmlessly — the unconditional read stays format-safe
        // blank decodes harmlessly (no crash, no garbage params); the path
        // normalizes to "" per the T85b trim contract — TextUtils.isEmpty
        // is false for " ", so an untrimmed blank would read as a REAL path
        TLRPC.Message.Piggyback pb = TLRPC.Message.decodeParamsPiggyback(" ", null);
        assertEquals("", pb.attachPath);
        assertTrue(pb.params == null || pb.params.isEmpty());
    }
}
