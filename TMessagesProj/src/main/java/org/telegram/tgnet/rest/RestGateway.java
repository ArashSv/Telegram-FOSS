package org.telegram.tgnet.rest;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

import java.io.IOException;

/**
 * T3: the single REST gateway per account towards the MyMessenger backend
 * (contract: mymessenger-backend docs/API.md v1; deployed under {@link #BASE_URL}).
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>v1 envelope parsing, including a {@code MALFORMED_RESPONSE} guard — a
 *       shared host answers proxy/PHP failures with HTML, which must surface as
 *       a typed error, never as a parser crash;</li>
 *   <li>{@code Authorization: Bearer} injection from {@link RestAuthStore};</li>
 *   <li>proactive refresh when the client clock says the access token is nearly
 *       spent, plus reactive refresh on 401 {@code TOKEN_EXPIRED} — both funnel
 *       through the single-flight claim in {@link RestAuthStore}, and a request
 *       is retried <b>once</b> at most. There is no retry loop by construction;</li>
 *   <li>NO automatic session destruction (T10): a rejected refresh surfaces as
 *       a typed error and the tokens stay. The only session-destruction path is
 *       the user's manual logout (MessagesController.performLogout).</li>
 * </ul>
 *
 * <p>Threading: every method blocks on network I/O — worker threads only.
 * Nothing here is wired into the app yet; this is the typed API that
 * LoginActivity (T4) and the ConnectionsManager facade (T5) will consume.
 * {@link RestAuthStore} remains the single source of truth for tokens; the
 * gateway only persists what the server hands out.
 */
public final class RestGateway {

    public static final String BASE_URL = "https://xorbit.ir/tele/api/v1/";

    private static final int DEFAULT_TOKEN_TTL_SECONDS = 7 * 24 * 60 * 60; // 7 days, API.md §11
    private static final int REFRESH_AWAIT_TIMEOUT_MS = 20 * 1000;
    private static final int REFRESH_AWAIT_SLEEP_MS = 200;

    /**
     * T8 reliability: extra transport-level attempts for the IDEMPOTENT file
     * routes (init/chunk/finalize/metadata/download — all safe to re-issue by
     * contract: a retried part overwrites itself, finalize is idempotent,
     * init under RestFileBridge's lock may at worst orphan a row for the
     * server-side cleanup tool). Rationale: FileUploadOperation fails the
     * WHOLE upload on one part error — a 300 MB video is ~2400 part requests,
     * and a single Wi-Fi/LTE handover would otherwise kill the send. Only
     * network-level failures retry; typed API errors (VALIDATION_ERROR,
     * PAYLOAD_TOO_LARGE, ...) propagate untouched. Messaging routes are NOT
     * covered — the tree owns their retry semantics.
     */
    private static final int FILE_TRANSPORT_RETRIES = 2;
    private static final long FILE_RETRY_BACKOFF_MS = 600;

    /** Notified when a token family is revoked or absent and a fresh login is required. */
    public interface SessionInvalidListener {
        void onSessionInvalid(int account);
    }

    /** Result of {@link #checkPhone(String)} (API.md §3.1, T50). */
    public static final class CheckPhoneResult {
        public final boolean registered;
        /** Telegram-style hint, returned for REGISTERED numbers only (may be null). */
        public final String passwordHint;

        CheckPhoneResult(boolean registered, String passwordHint) {
            this.registered = registered;
            this.passwordHint = passwordHint;
        }
    }

    /** Result of the password login / register / change calls (API.md §3, T50). */
    public static final class VerifyResult {
        public final boolean isNewUser;
        public final TLRPC.TL_user user;

        VerifyResult(boolean isNewUser, TLRPC.TL_user user) {
            this.isNewUser = isNewUser;
            this.user = user;
        }
    }

    private static final RestGateway[] instances = new RestGateway[UserConfig.MAX_ACCOUNT_COUNT];

    /** Per-account singleton, keyed like the rest of the app (0..MAX_ACCOUNT_COUNT-1). */
    public static RestGateway getInstance(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            FileLog.e("RestGateway: invalid account " + account + ", clamping to 0");
            account = 0;
        }
        RestGateway gateway;
        synchronized (RestGateway.class) {
            gateway = instances[account];
            if (gateway == null) {
                gateway = new RestGateway(account);
                instances[account] = gateway;
            }
        }
        return gateway;
    }

    private final int account;
    private final RestAuthStore store;
    private volatile SessionInvalidListener sessionInvalidListener;

    private RestGateway(int account) {
        this.account = account;
        this.store = RestAuthStore.getInstance(account);
    }

    public void setSessionInvalidListener(SessionInvalidListener listener) {
        this.sessionInvalidListener = listener;
    }

    // ------------------------------------------------------------------ auth API

    /**
     * POST /auth/check-phone.php — pre-auth, no bearer (T50 password-first auth).
     * The single gate that decides the next page: unregistered → password setup,
     * registered → the "already registered" dialog → password entry. Backend
     * codes surfaced on failure: VALIDATION_ERROR, TOO_MANY_ATTEMPTS.
     */
    /**
     * POST /auth/check-phone.php — T50 password-first auth. v2.9.3: the
     * caller decides the auth context — null = bootstrap (anonymous; the
     * server never gates first-time logins), non-null = the presented
     * session the server's session-aware entitlement classifies (self
     * re-auth vs owner multi-account vs clean additive refusal).
     */
    public CheckPhoneResult checkPhone(String phone, String authBearer) {
        JSONObject body = put(new JSONObject(), "phone", phone);
        JSONObject response = unauthenticatedRequest("POST", "auth/check-phone.php", body, authBearer);
        return new CheckPhoneResult(
                response.optBoolean("registered", false),
                response.optString("password_hint", null));
    }

    /**
     * POST /auth/register.php — creates the account for a NEW number with its
     * two-step-verification password (API.md §3.2, T50). Persists the returned
     * token pair on success. Backend codes: VALIDATION_ERROR (weak password /
     * bad number), ACCOUNT_EXISTS (409), TOO_MANY_ATTEMPTS.
     */
    public VerifyResult register(String phone, String password, String hint, String authBearer) {
        JSONObject body = put(new JSONObject(), "phone", phone);
        put(body, "password", password);
        if (hint != null && hint.length() > 0) {
            put(body, "hint", hint);
        }
        JSONObject response = unauthenticatedRequest("POST", "auth/register.php", body, authBearer);
        persistTokens(response);
        return new VerifyResult(true, selfUser(response));
    }

    /**
     * POST /auth/login.php — existing number + password (API.md §3.3, T50).
     * Persists the token pair on success. Backend codes: PASSWORD_INVALID (400,
     * uniform for unknown numbers), TOO_MANY_ATTEMPTS (429 lockout).
     */
    public VerifyResult loginWithPassword(String phone, String password, String authBearer) {
        JSONObject body = put(new JSONObject(), "phone", phone);
        put(body, "password", password);
        JSONObject response = unauthenticatedRequest("POST", "auth/login.php", body, authBearer);
        persistTokens(response);
        return new VerifyResult(false, selfUser(response));
    }

    /**
     * POST /auth/verify-password.php (bearer) — the privacy section's "current
     * password" step before the change wizard (API.md §3.4, T50).
     */
    public boolean verifyPassword(String password) {
        JSONObject body = put(new JSONObject(), "password", password);
        authenticatedRequest("POST", "auth/verify-password.php", body);
        return true;
    }

    /**
     * POST /auth/change-password.php (bearer) — replaces the password, bumps
     * the server-side session era and revokes every OTHER device (API.md §3.5,
     * T50). The response carries a FRESH token pair for THIS device, which is
     * persisted here. An optional hint param (may be null = keep stored).
     */
    public VerifyResult changePassword(String currentPassword, String newPassword, String hint) {
        JSONObject body = put(new JSONObject(), "current_password", currentPassword);
        put(body, "new_password", newPassword);
        if (hint != null && hint.length() > 0) {
            put(body, "hint", hint);
        }
        JSONObject response = authenticatedRequest("POST", "auth/change-password.php", body);
        persistTokens(response);
        return new VerifyResult(false, selfUser(response));
    }

    /**
     * GET /auth/me.php — validates the stored session against the server,
     * refreshing first when the client clock considers the access token spent.
     * Throws {@code XoApiException#isSessionInvalid()} when no valid session exists.
     */
    public TLRPC.TL_user me() {
        JSONObject response = authenticatedRequest("GET", "auth/me.php", null);
        return selfUser(response);
    }

    // ------------------------------------------------------------------ messaging API (T5/T6)

    /** GET /chats/list.php — all chats, newest first, with last_message + unread_count. */
    public JSONArray chatsList() {
        JSONObject response = authenticatedRequest("GET", "chats/list.php", null);
        return response.optJSONArray("chats");
    }

    /**
     * POST /chats/create.php — find-or-create private chat (deterministic
     * pair_key makes repeated calls idempotent). Returns the chat JSON.
     */
    public JSONObject createPrivateChat(long peerUserId) {
        JSONObject body = put(new JSONObject(), "type", "private");
        putNumber(body, "peer_user_id", peerUserId);
        return authenticatedRequest("POST", "chats/create.php", body);
    }

    /**
     * T78: POST /chats/create.php {type: "secret"} — find-or-create the
     * SEPARATE secret chat with a peer (pair_key namespace "secret:a:b",
     * idempotent). The secret chat is a distinct row: the cloud chat of the
     * same pair keeps existing and working beside it.
     */
    public JSONObject createSecretChat(long peerUserId) {
        JSONObject body = put(new JSONObject(), "type", "secret");
        putNumber(body, "peer_user_id", peerUserId);
        return authenticatedRequest("POST", "chats/create.php", body);
    }

    /**
     * GET /messages/history.php — two modes: maxId > 0 scrolls back (older
     * than maxId), maxId == 0 loads the newest page. Returns ascending.
     */
    public JSONArray history(long chatId, int maxId, int limit) {
        StringBuilder url = new StringBuilder("messages/history.php?chat_id=").append(chatId);
        url.append("&max_id=").append(Math.max(0, maxId));
        url.append("&limit=").append(Math.max(1, Math.min(100, limit)));
        JSONObject response = authenticatedRequest("GET", url.toString(), null);
        return response.optJSONArray("messages");
    }

    /** POST /messages/send.php — text only in v1 client scope (media = T8). */
    public JSONObject send(long chatId, String content, int replyToId) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        put(body, "content", content);
        if (replyToId > 0) {
            putNumber(body, "reply_to_id", replyToId);
        }
        return authenticatedRequest("POST", "messages/send.php", body);
    }

    /**
     * POST /chats/set-mode.php — T80: flip a private chat's encryption mode
     * ("cloud" | "secret"). Secret requires BOTH members to hold registered
     * keys (400 E2EE_KEYS_MISSING otherwise — surface it, never swallow).
     * Both members' devices learn the flip through the chat_mode sync event.
     */
    public JSONObject setChatMode(long chatId, String mode) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        put(body, "mode", mode);
        return authenticatedRequest("POST", "chats/set-mode.php", body);
    }

    // ------------------------------------------------------------------ T88: group invite links

    /** POST /chats/invite.php {chat_id} — find-or-create the group's ONE permanent invite link. */
    public JSONObject inviteCreate(long chatId) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        return authenticatedRequest("POST", "chats/invite.php", body);
    }

    /** GET /chats/invite_info.php?hash= — the pre-join dialog contract. */
    public JSONObject inviteInfo(String hash) {
        return authenticatedRequest("GET", "chats/invite_info.php?hash=" + hash, null);
    }

    /** POST /chats/join.php {hash} — join a group by its invite hash. */
    public JSONObject inviteJoin(String hash) {
        JSONObject body = put(new JSONObject(), "hash", hash);
        return authenticatedRequest("POST", "chats/join.php", body);
    }

    // ------------------------------------------------------------------ T71: E2EE key transport

    /**
     * POST an E2EE key-management call (e2ee/keys/register.php,
     * e2ee/keys/refill.php). The bodies carry PUBLIC key material only —
     * see XoE2EEApi for the contract and docs/API.md §e2ee for the wire
     * format.
     */
    public JSONObject e2eePost(String path, String jsonBody) throws org.json.JSONException {
        return authenticatedRequest("POST", path, new JSONObject(jsonBody));
    }

    /** GET an E2EE key-management call (e2ee/keys/bundle.php?user_id=N). */
    public JSONObject e2eeGet(String path) {
        return authenticatedRequest("GET", path, null);
    }

    /**
     * POST /messages/edit.php {message_id, content} — text & caption edits
     * (T38/13). The backend validates ownership + membership server-side,
     * persists content + edited_at, pushes message_edit to the other
     * members, and answers {message: fresh json}.
     */
    public JSONObject messagesEdit(long chatId, int messageId, String content) {
        JSONObject body = putNumber(new JSONObject(), "message_id", messageId);
        put(body, "content", content);
        return authenticatedRequest("POST", "messages/edit.php", body);
    }

    /** POST /messages/read.php — idempotent on the server (only advances). */
    public JSONObject read(long chatId, int maxId) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        putNumber(body, "max_id", maxId);
        return authenticatedRequest("POST", "messages/read.php", body);
    }

    /** POST /messages/delete.php — delete-for-everyone semantics, 100 ids max. */
    public JSONObject delete(long chatId, int[] messageIds) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        JSONArray ids = new JSONArray();
        for (int id : messageIds) {
            ids.put(id);
        }
        try {
            body.put("message_ids", ids);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for message_ids", e);
        }
        return authenticatedRequest("POST", "messages/delete.php", body);
    }

    /**
     * POST /chats/delete-dialog.php (T39, backend v2.1.0) — per-user dialog
     * deletion. just_clear=false = "delete chat" (excluded from chats/list
     * until a newer message arrives); just_clear=true = "clear history" (the
     * dialog stays listed but empty). messages/history.php clips everything
     * at hidden_before for this user. Response {ok, chat_id, just_clear,
     * hidden_before}.
     */
    public JSONObject deleteDialog(long chatId, boolean justClear) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        try {
            body.put("just_clear", justClear);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for just_clear", e);
        }
        return authenticatedRequest("POST", "chats/delete-dialog.php", body);
    }

    /**
     * POST /chats/kick.php {chat_id, user_id} (T40, backend v2.2.0) — remove
     * another member from a basic group (creator removes admins+members,
     * admin removes plain members only). Response: the authoritative
     * post-kick snapshot {members, count, chat, removed_user_id}.
     */
    public JSONObject kickChatMember(long chatId, long userId) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        putNumber(body, "user_id", userId);
        return authenticatedRequest("POST", "chats/kick.php", body);
    }

    /**
     * POST /chats/leave.php {chat_id} (T40, backend v2.2.0) — remove the
     * CALLER from a basic group (creator cannot leave — delete the group
     * instead). Response: {ok, chat_id}.
     */
    public JSONObject leaveChat(long chatId) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        return authenticatedRequest("POST", "chats/leave.php", body);
    }

    /**
     * POST /chats/promote.php {chat_id, user_id, is_admin} (T40, backend
     * v2.2.0) — creator-only promote to admin / demote to member. Response:
     * the authoritative snapshot {members, count, chat}.
     */
    public JSONObject setChatAdmin(long chatId, long userId, boolean isAdmin) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        putNumber(body, "user_id", userId);
        try {
            body.put("is_admin", isAdmin);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for is_admin", e);
        }
        return authenticatedRequest("POST", "chats/promote.php", body);
    }

    /**
     * POST /chats/delete.php {chat_id} (T40, backend v2.2.0) — delete the
     * group FOR EVERYONE (creator-only; hard-deletes chats, memberships,
     * hidden dialogs and messages). Response: {ok, chat_id}.
     */
    public JSONObject deleteChat(long chatId) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        return authenticatedRequest("POST", "chats/delete.php", body);
    }

    /** GET /users/get.php?ids=1,2,3 — hydration only, no search in v1. */
    public JSONArray usersGet(long[] userIds) {
        if (userIds == null || userIds.length == 0) {
            return new JSONArray();
        }
        StringBuilder ids = new StringBuilder();
        for (int a = 0; a < userIds.length; a++) {
            if (a > 0) {
                ids.append(',');
            }
            ids.append(userIds[a]);
        }
        JSONObject response = authenticatedRequest("GET", "users/get.php?ids=" + ids, null);
        return response.optJSONArray("users");
    }

    /**
     * GET /sync/index.php — short-polling page; cursor contract API.md §9.
     * T49 (v2.5.0): the poll doubles as the presence heartbeat — presence=true
     * (foreground) lets the backend piggyback a throttled last_seen touch on
     * this very request; presence=false (backgrounded) never touches. No
     * separate presence traffic exists in steady state.
     */
    public JSONObject sync(long cursor, int limit, boolean presence) {
        String url = "sync/index.php?cursor=" + Math.max(0, cursor)
                + "&limit=" + Math.max(1, Math.min(500, limit))
                + "&presence=" + (presence ? 1 : 0);
        return authenticatedRequest("GET", url, null);
    }

    public JSONObject sync(long cursor, int limit) {
        return sync(cursor, limit, true);
    }

    /**
     * POST /users/presence.php (T49, backend v2.5.0) — the EXPLICIT transition
     * signal ("online" = screen on/foreground, "offline" = screen off/background).
     * Fire-and-forget by contract: it fires only on the two rare state edges,
     * never in a loop; the steady state is the piggyback above. Answers {ok}.
     */
    public JSONObject presencePing(String state) {
        JSONObject body = put(new JSONObject(), "state", state);
        return authenticatedRequest("POST", "users/presence.php", body);
    }

    // ------------------------------------------------------------------ file & media API (T8)

    /**
     * POST /files/init.php — streaming start (size always 0: the tree decides
     * part counts, may extend them on the fly, and the real size is computed
     * from the assembled blob at finalize). Returns the backend file_id.
     */
    public long fileInit(int chunksTotalEstimate) {
        JSONObject body = putNumber(new JSONObject(), "size", 0);
        putNumber(body, "chunks_total", Math.max(1, chunksTotalEstimate));
        JSONObject response = fileRequestRetry("files/init.php",
                () -> authenticatedRequest("POST", "files/init.php", body));
        return response.optLong("file_id", 0);
    }

    /**
     * POST /files/chunk.php?file_id=&index=&len= — raw octet-stream part (128 KB
     * Telegram-style; idempotent: a retried part overwrites itself). T14:
     * {@code realLen} declares the true byte count when the body is PADDED —
     * the host WAF rejects binary POST bodies under ~10 KB (short final tails
     * and small thumbnails), so the dispatcher pads sub-32 KB bodies to 32 KB
     * and the backend truncates back to {@code len} before storing. 0 = no
     * padding (body is exact).
     *
     * @return the byte count the server actually stored (backend v1.2.2+);
     *         -1 when the backend predates the field — the caller then skips
     *         the part-level integrity check.
     */
    public long fileChunk(long backendFileId, int index, byte[] bytes, int realLen) {
        String q = "?file_id=" + backendFileId + "&index=" + index;
        if (realLen > 0 && realLen < bytes.length) {
            q += "&len=" + realLen;
        }
        final String query = q;
        JSONObject response = fileRequestRetry("files/chunk.php",
                () -> authenticatedBinaryPost(
                        "files/chunk.php" + query, bytes));
        if (!response.optBoolean("ok", false)) {
            throw new XoApiException(200, XoApiException.MALFORMED_RESPONSE, "chunk answer without ok");
        }
        return response.optLong("size", -1);
    }

    /**
     * T29: part upload WITH content attestation — the backend v1.3 echoes
     * sha256 of the bytes it actually stored (after &len= truncation), so the
     * dispatcher can detect a request body that arrived cut or byte-mangled
     * but length-consistent (the one corruption class the size echo cannot
     * see). Returns the raw envelope; callers read "size" and "sha256".
     */
    public JSONObject fileChunkAttested(long backendFileId, int index, byte[] bytes, int realLen) {
        String q = "?file_id=" + backendFileId + "&index=" + index;
        if (realLen > 0 && realLen < bytes.length) {
            q += "&len=" + realLen;
        }
        final String query = q;
        JSONObject response = fileRequestRetry("files/chunk.php",
                () -> authenticatedBinaryPost(
                        "files/chunk.php" + query, bytes));
        if (!response.optBoolean("ok", false)) {
            throw new XoApiException(200, XoApiException.MALFORMED_RESPONSE, "chunk answer without ok");
        }
        return response;
    }

    public long fileChunk(long backendFileId, int index, byte[] bytes) {
        return fileChunk(backendFileId, index, bytes, 0);
    }

    /**
     * POST /files/finalize.php — assembles + inspects the blob server-side and
     * returns the v1.1 File JSON (kind/width/height/duration/thumb_file_id/
     * sha256). {@code mediaMime/mediaName/width/height/duration} are the
     * client-declared values the server cannot detect itself (video/audio);
     * images are fully server-validated. Idempotent on ready files.
     */
    public JSONObject fileFinalize(long backendFileId, int chunksTotal, String mediaMime, String mediaName,
                                   Integer width, Integer height, Integer duration, long declaredBytes) {
        return fileFinalize(backendFileId, chunksTotal, mediaMime, mediaName, width, height, duration, declaredBytes, false);
    }

    /**
     * POST /files/finalize.php — assembles + inspects the blob server-side and
     * returns the v1.1 File JSON (kind/width/height/duration/thumb_file_id/
     * sha256). {@code mediaMime/mediaName/width/height/duration} are the
     * client-declared values the server cannot detect itself (video/audio);
     * images are fully server-validated. Idempotent on ready files.
     *
     * <p>T46: {@code asGif} declares the Telegram-style GIF contract — the
     * upload is a MUTED MP4 animated document (the send editor's mute toggle).
     * The backend answers kind='gif' over the detected video family (keeping
     * the real mime + the 25MB gif cap); it only trusts the flag when its own
     * magic-byte inspection sees video bytes.
     */
    public JSONObject fileFinalize(long backendFileId, int chunksTotal, String mediaMime, String mediaName,
                                   Integer width, Integer height, Integer duration, long declaredBytes, boolean asGif) {
        JSONObject body = putNumber(new JSONObject(), "file_id", backendFileId);
        putNumber(body, "chunks_total", Math.max(1, chunksTotal));
        if (declaredBytes > 0) {
            // T14: exact streamed byte total — the backend cross-checks it
            // against the assembled blob (truncation/corruption detector).
            putNumber(body, "size", declaredBytes);
        }
        if (mediaMime != null && mediaMime.length() > 0) {
            put(body, "mime_type", mediaMime);
        }
        if (mediaName != null && mediaName.length() > 0) {
            put(body, "name", mediaName);
        }
        if (width != null && width > 0) {
            putNumber(body, "width", width);
        }
        if (height != null && height > 0) {
            putNumber(body, "height", height);
        }
        if (duration != null && duration > 0) {
            putNumber(body, "duration", duration);
        }
        if (asGif) {
            putBool(body, "as_gif", true);
        }
        return fileRequestRetry("files/finalize.php",
                () -> authenticatedRequest("POST", "files/finalize.php", body));
    }

    /**
     * T71: E2EE finalize — declares the upload as an END-TO-END ENCRYPTED
     * blob: the backend skips ALL content inspection (there is nothing to
     * inspect — the bytes are ciphertext), stamps kind='e2ee' with
     * application/octet-stream, and applies the global size cap. No mime,
     * name, or dimensions are ever declared (privacy: the real ones ride
     * the encrypted message envelope).
     */
    public JSONObject fileFinalizeE2ee(long backendFileId, int chunksTotal, long declaredBytes) {
        JSONObject body = putNumber(new JSONObject(), "file_id", backendFileId);
        putNumber(body, "chunks_total", Math.max(1, chunksTotal));
        if (declaredBytes > 0) {
            putNumber(body, "size", declaredBytes);
        }
        putBool(body, "e2ee", true);
        return fileRequestRetry("files/finalize.php",
                () -> authenticatedRequest("POST", "files/finalize.php", body));
    }

    /** GET /files/get.php?file_id= — v1.1 metadata (kind/dimensions/thumb_file_id/sha256); thumb resolution + resume awareness. */
    public JSONObject fileMetadata(long backendFileId) {
        return fileRequestRetry("files/get.php",
                () -> authenticatedRequest("GET", "files/get.php?file_id=" + backendFileId, null));
    }

    /**
     * T31: ONE authed binary window request, for {@link XoFileTransport} (the
     * download path's single owner). Auth + refresh stay here; length and
     * content verification live in the transport. No retry loop here — the
     * transport retries each window on a fresh connection with the same
     * idempotent semantics this class applies to JSON routes.
     */
    public XoHttp.BinaryResponse binaryWindow(long backendFileId, long startInclusive, long endInclusive) {
        RestAuthStore.TokenSet tokens = requireTokens("files/download.php");
        try {
            return XoHttp.binaryRequest(BASE_URL + "files/download.php?file_id=" + backendFileId,
                    tokens.accessToken, startInclusive, endInclusive);
        } catch (IOException e) {
            FileLog.e("RestGateway: transport failure on file window", e);
            throw new XoTransportException("file window failed: " + e.getMessage(), e);
        }
    }

    /**
     * Transport-retry wrapper for the idempotent file routes (see the class
     * constants for the reasoning). {@code XoTransportException} (DNS/TLS/
     * timeout/reset) retries with a small linear backoff; typed
     * {@link XoApiException} answers NEVER retry — the server said no, and
     * resending the same bytes cannot change its mind.
     */
    private <T> T fileRequestRetry(String path, FileRequest<T> request) {
        XoTransportException last = null;
        for (int attempt = 0; attempt <= FILE_TRANSPORT_RETRIES; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(FILE_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw last != null ? last : new XoTransportException(path + " interrupted", e);
                }
            }
            try {
                return request.run();
            } catch (XoTransportException e) {
                last = e;
                FileLog.w("RestGateway: transport retry " + attempt + "/" + FILE_TRANSPORT_RETRIES + " on " + path);
            }
        }
        throw last;
    }

    /** Work unit for {@link #fileRequestRetry} (checked-exception-free lambda target). */
    private interface FileRequest<T> {
        T run();
    }

    /**
     * POST /messages/send.php with {@code media_file_id} — the media message
     * contract (media ≠ file: only the reference travels in the message). The
     * response carries the full message JSON (media joined by the backend).
     */
    public JSONObject sendMedia(long chatId, long mediaFileId, String caption, int replyToId) {
        return sendMedia(chatId, mediaFileId, caption, replyToId, 0);
    }

    /**
     * POST /messages/send.php with {@code media_file_id} — the media message
     * contract (media ≠ file: only the reference travels in the message). The
     * response carries the full message JSON (media joined by the backend).
     * T14: {@code thumbFileId} > 0 links a client-uploaded thumbnail (the
     * tree uploads video/document thumbs as separate files) — the backend
     * validates + links it, and the receive mapper plants the doc thumb.
     */
    public JSONObject sendMedia(long chatId, long mediaFileId, String caption, int replyToId, long thumbFileId) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        putNumber(body, "media_file_id", mediaFileId);
        put(body, "content", caption == null ? "" : caption);
        if (thumbFileId > 0) {
            putNumber(body, "thumb_file_id", thumbFileId);
        }
        if (replyToId > 0) {
            putNumber(body, "reply_to_id", replyToId);
        }
        return authenticatedRequest("POST", "messages/send.php", body);
    }

    // ------------------------------------------------------------------ T56: albums + forward + pin (backend v2.7.0)

    /**
     * POST /messages/forward.php {to_chat_id, message_ids[], drop_author,
     * drop_media_captions} — Telegram-style forwarding, up to 100 source
     * messages per call (the tree batches them in TL_messages_forwardMessages).
     * The backend copies by reference (media shared, no re-upload), stamps the
     * forward header (origin-resolution + forward-of-forward inheritance
     * server-side) and answers {messages:[...]} in EXACT request order — the
     * dispatcher pairs each row with req.random_id for the TL_updateMessageID
     * echoes. v2.9.1 (T57): drop_media_captions rides along, so the
     * "without captions" forward finally strips the text server-side instead
     * of re-introducing it when the server rows replace the placeholders.
     */
    public JSONObject forward(long toChatId, int[] messageIds, boolean dropAuthor, boolean dropMediaCaptions) {
        JSONObject body = putNumber(new JSONObject(), "to_chat_id", toChatId);
        JSONArray ids = new JSONArray();
        for (int id : messageIds) {
            ids.put(id);
        }
        try {
            body.put("message_ids", ids);
            body.put("drop_author", dropAuthor);
            body.put("drop_media_captions", dropMediaCaptions);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for forward body", e);
        }
        return authenticatedRequest("POST", "messages/forward.php", body);
    }

    /**
     * POST /messages/send-multi.php {chat_id, items:[{media_file_id,
     * content}...]} — the album contract. The whole request IS one album:
     * the SERVER assigns one fresh 64-bit group_id shared by every copy
     * (exactly what a Telegram server does for sendMultiMedia), inserts all
     * rows atomically and answers {group_id, messages:[...]} in item order —
     * the dispatcher pairs each row with the request's random_id.
     */
    public JSONObject sendMultiMedia(long chatId, JSONArray items) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        try {
            body.put("items", items);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for send-multi body", e);
        }
        return authenticatedRequest("POST", "messages/send-multi.php", body);
    }

    /** POST /chats/pin.php {chat_id, pinned} — per-user dialog pin toggle (TL_boolTrue). */
    public JSONObject toggleDialogPin(long chatId, boolean pinned) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        try {
            body.put("pinned", pinned);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for pin body", e);
        }
        return authenticatedRequest("POST", "chats/pin.php", body);
    }

    /**
     * POST /chats/pin-order.php {chat_ids[]} — FULL sync of the pinned set
     * in display order (first = topmost); rows not listed get unpinned
     * server-side. Feeds from TL_messages_reorderPinnedDialogs, so drag-
     * reorder and the preview-menu pin/unpin converge on every device.
     */
    public JSONObject pinOrder(int[] chatIds) {
        JSONObject body = new JSONObject();
        JSONArray ids = new JSONArray();
        for (int id : chatIds) {
            ids.put(id);
        }
        try {
            body.put("chat_ids", ids);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for pin-order body", e);
        }
        return authenticatedRequest("POST", "chats/pin-order.php", body);
    }

    // ------------------------------------------------------------------ T32: groups + avatars + profile (backend v1.5.0)

    /**
     * POST /chats/create.php {type:"group", title, member_ids} — group
     * creation. Response {chat, created}; the caller wraps the chat json into
     * the TL_messages_invitedUsers contract the tree's createChat expects.
     */
    public JSONObject createGroupChat(String title, long[] memberIds) {
        JSONObject body = put(new JSONObject(), "type", "group");
        put(body, "title", title);
        if (memberIds != null && memberIds.length > 0) {
            JSONArray ids = new JSONArray();
            for (long id : memberIds) {
                ids.put(id);
            }
            try {
                body.put("member_ids", ids);
            } catch (JSONException e) {
                throw new IllegalStateException("static JSON build failed for member_ids", e);
            }
        }
        return authenticatedRequest("POST", "chats/create.php", body);
    }

    /** POST /chats/add-member.php {chat_id, user_id} — creator/admin only on the backend. */
    public JSONObject addChatMember(long chatId, long userId) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        putNumber(body, "user_id", userId);
        return authenticatedRequest("POST", "chats/add-member.php", body);
    }

    /** POST /chats/edit.php {chat_id, title} — group rename (creator/admin). */
    public JSONObject editChatTitle(long chatId, String title) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        put(body, "title", title);
        return authenticatedRequest("POST", "chats/edit.php", body);
    }

    /** POST /chats/set-photo.php {chat_id, file_id} — group avatar (creator/admin). */
    public JSONObject setChatPhoto(long chatId, long fileId) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        putNumber(body, "file_id", fileId);
        return authenticatedRequest("POST", "chats/set-photo.php", body);
    }

    /** POST /chats/set-photo.php {chat_id, remove:true} — clear the group avatar (v1.8). */
    public JSONObject clearChatPhoto(long chatId) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        try {
            body.put("remove", true);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for remove", e);
        }
        return authenticatedRequest("POST", "chats/set-photo.php", body);
    }

    /** POST /users/set-photo.php {file_id} — own avatar from an uploaded image. */
    public JSONObject setUserPhoto(long fileId) {
        JSONObject body = putNumber(new JSONObject(), "file_id", fileId);
        return authenticatedRequest("POST", "users/set-photo.php", body);
    }

    /** POST /users/delete-photo.php {} — clear the own avatar. */
    public JSONObject deleteUserPhoto() {
        return authenticatedRequest("POST", "users/delete-photo.php", new JSONObject());
    }

    // ------------------------------------------------------------------ T42: saved GIFs

    /**
     * GET /gifs/list.php — the caller's saved-GIF collection (max 30, newest
     * first): {ok, gifs:[file json...], hash, max}. Each entry parses through
     * TlJsonMapper.parseMedia in the dispatcher (kind='gif' -> animated doc).
     */
    public JSONObject getGifs() {
        return authenticatedRequest("GET", "gifs/list.php", null);
    }

    /**
     * POST /gifs/save.php {file_id, unsave} — add (unsave=false) or remove
     * (unsave=true) a gif from the caller's collection. GIFS_LIMIT (400)
     * answers when the collection already holds 30 gifs.
     */
    public JSONObject saveGif(long fileId, boolean unsave) {
        JSONObject body = putNumber(new JSONObject(), "file_id", fileId);
        try {
            body.put("unsave", unsave);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for unsave", e);
        }
        return authenticatedRequest("POST", "gifs/save.php", body);
    }

    // ------------------------------------------------------------------ T61: privacy rules + blocked users

    /**
     * GET /privacy/get.php — the caller's WHOLE privacy rule set in one
     * payload: {ok, rules:{<key>:{base, allowed[], disallowed[]}}, users:[…],
     * updated_at}. Keys are the wire strings ("status_timestamp", "photo",
     * "about", "chat_invite"); the dispatcher filters per request key. The
     * users array carries the public json of every exception user referenced
     * by any rule (upstream putUsers hydrates them).
     */
    public JSONObject privacyGet() {
        return authenticatedRequest("GET", "privacy/get.php", null);
    }

    /**
     * POST /privacy/set.php {key, base, allowed?, disallowed?} — write ONE
     * key's rule (base = "everybody" | "contacts" | "nobody"; exception id
     * arrays optional). Answers the same shape as privacy/get (the written
     * key + full users list), so the dispatcher can return a genuine
     * TL_account_privacyRules and the upstream cascade fires unchanged.
     */
    public JSONObject privacySet(String key, String base, org.json.JSONArray allowed, org.json.JSONArray disallowed) {
        JSONObject body = put(new JSONObject(), "key", key);
        try {
            body.put("base", base);
            if (allowed != null) {
                body.put("allowed", allowed);
            }
            if (disallowed != null) {
                body.put("disallowed", disallowed);
            }
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for privacy/set", e);
        }
        return authenticatedRequest("POST", "privacy/set.php", body);
    }

    /**
     * GET /blocked/list.php?offset=&limit= — the caller's blocked list,
     * newest first: {ok, count, blocked:[{user_id, date}], users:[…]}
     * (users = public json for the page's ids). count = the FULL list size
     * (slice semantics: blockedEndReached derives from page size < limit).
     */
    public JSONObject blockedList(int offset, int limit) {
        return authenticatedRequest("GET", "blocked/list.php?offset=" + offset + "&limit=" + limit, null);
    }

    /** POST /blocked/add.php {user_id} — block a user (idempotent). */
    public JSONObject blockedAdd(long userId) {
        JSONObject body = putNumber(new JSONObject(), "user_id", userId);
        return authenticatedRequest("POST", "blocked/add.php", body);
    }

    /** POST /blocked/remove.php {user_id} — unblock a user (idempotent). */
    public JSONObject blockedRemove(long userId) {
        JSONObject body = putNumber(new JSONObject(), "user_id", userId);
        return authenticatedRequest("POST", "blocked/remove.php", body);
    }

    // ------------------------------------------------------------------ T33: usernames + bio + deep links

    /**
     * GET /users/username-check.php?username=… — live availability state
     * (always 200: available/reason is UI state, not an error surface).
     */
    public JSONObject usernameCheck(String username) {
        return authenticatedRequest("GET", "users/username-check.php?username=" + android.net.Uri.encode(username), null);
    }

    /** POST /users/username-set.php {username} — empty string clears (backend contract). */
    public JSONObject usernameSet(String username) {
        JSONObject body = put(new JSONObject(), "username", username);
        return authenticatedRequest("POST", "users/username-set.php", body);
    }

    /** GET /users/resolve.php?username=… — @username deep-link resolution. */
    public JSONObject resolveUsername(String username) {
        return authenticatedRequest("GET", "users/resolve.php?username=" + android.net.Uri.encode(username), null);
    }

    /**
     * POST /users/edit.php {display_name?, bio?} — null omits the field so the
     * backend's "at least one of" contract stays truthful for bio-only edits
     * (ChangeBioActivity) and name-only edits (ChangeNameActivity).
     */
    public JSONObject updateProfile(String displayName, String bio) {
        JSONObject body = new JSONObject();
        if (displayName != null) {
            put(body, "display_name", displayName);
        }
        if (bio != null) {
            put(body, "bio", bio);
        }
        return authenticatedRequest("POST", "users/edit.php", body);
    }

    /**
     * POST /users/edit.php {display_name} — the signup NAME page (T50): the
     * account already exists (register.php issued the token pair); this only
     * replaces the placeholder display name. Returns the same VerifyResult
     * shape the password calls use so onAuthSuccess stays shared.
     */
    public VerifyResult setDisplayName(String displayName) {
        JSONObject response = updateProfile(displayName, null);
        return new VerifyResult(false, selfUser(response));
    }

    // ------------------------------------------------------------------ T35: group full info + group about + contacts

    /**
     * GET /chats/members.php?chat_id=… — group members + roles + the viewer's
     * chat payload (v1.8): one call feeds the TL_messages_chatFull contract
     * (members, about, chat surfaces).
     */
    public JSONObject chatMembers(long chatId) {
        return authenticatedRequest("GET", "chats/members.php?chat_id=" + chatId, null);
    }

    /**
     * POST /chats/edit.php {chat_id, about} — group description (v1.8).
     * Separate from editChatTitle so "at least one of" holds per request;
     * empty string clears the about on the backend.
     */
    public JSONObject editChatAbout(long chatId, String about) {
        JSONObject body = putNumber(new JSONObject(), "chat_id", chatId);
        put(body, "about", about);
        return authenticatedRequest("POST", "chats/edit.php", body);
    }

    /**
     * GET /contacts/list.php — the caller's registered contacts. Answers the
     * {ok, contacts:[…], saved_count} envelope; the dispatcher maps it onto
     * TL_contacts_contacts.
     */
    public JSONObject contactsGet() {
        return authenticatedRequest("GET", "contacts/list.php", null);
    }

    /**
     * POST /contacts/save.php {user_id?|phone?, name} — add or rename a
     * contact. Exactly one of userId/phone; userId derives the phone
     * server-side (Add-to-contacts from a profile), phone is the New-contact
     * path. Response {contact, user?, saved_count}.
     */
    public JSONObject contactsSave(Long userId, String phone, String name) {
        JSONObject body = put(new JSONObject(), "name", name);
        if (userId != null) {
            putNumber(body, "user_id", userId);
        } else {
            put(body, "phone", phone);
        }
        return authenticatedRequest("POST", "contacts/save.php", body);
    }

    /** POST /contacts/delete.php {user_ids:[…]} — remove contacts by user id. */
    public JSONObject contactsDelete(long[] userIds) {
        JSONObject body = new JSONObject();
        JSONArray ids = new JSONArray();
        for (long id : userIds) {
            ids.put(id);
        }
        try {
            body.put("user_ids", ids);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for user_ids", e);
        }
        return authenticatedRequest("POST", "contacts/delete.php", body);
    }

    /**
     * POST /contacts/import.php {contacts:[{phone, name}…]} — device-phonebook
     * batch sync (performSyncPhoneBook sends up to 500 entries per request).
     * The backend stores every entry and answers {imported, users, saved_count}
     * with ONLY the registered matches.
     */
    public JSONObject contactsImport(JSONObject[] entries) {
        JSONObject body = new JSONObject();
        JSONArray arr = new JSONArray();
        for (JSONObject entry : entries) {
            arr.put(entry);
        }
        try {
            body.put("contacts", arr);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for contacts", e);
        }
        return authenticatedRequest("POST", "contacts/import.php", body);
    }

    // ------------------------------------------------------------------ request core

    private JSONObject unauthenticatedRequest(String method, String path, JSONObject body) {
        return unauthenticatedRequest(method, path, body, null);
    }

    /**
     * Pre-auth request with an OPTIONAL auth-context bearer (v2.9.3): null
     * keeps the request truly anonymous (bootstrap — first login, post-logout
     * login, registration; never gated by the server); a non-null token lets
     * the server classify the request (self re-auth / owner multi-account /
     * additive refusal). The gateway never invents credentials — the flow
     * layer decides what, if anything, is presented.
     */
    private JSONObject unauthenticatedRequest(String method, String path, JSONObject body, String authBearer) {
        XoHttp.Response response = httpCall(method, path, body, authBearer);
        return parseEnvelope(response, path);
    }

    /**
     * Authenticated request with the 401 policy: proactive refresh when the
     * client clock says the token is nearly spent, reactive refresh on
     * TOKEN_EXPIRED/UNAUTHORIZED, retry once — never twice.
     */
    private JSONObject authenticatedRequest(String method, String path, JSONObject body) {
        for (int attempt = 0; attempt < 2; attempt++) {
            RestAuthStore.TokenSet tokens = requireTokens(path);
            XoHttp.Response response = httpCall(method, path, body, tokens.accessToken);
            if (response.code == 401 && attempt == 0) {
                String errorCode = envelopeErrorCode(response.body);
                boolean expired = XoApiException.TOKEN_EXPIRED.equals(errorCode)
                        || XoApiException.UNAUTHORIZED.equals(errorCode);
                if (expired) {
                    RestAuthStore.TokenSet current = store.getTokens();
                    if (current != null && !current.accessToken.equals(tokens.accessToken)) {
                        // T7d: another thread already rotated past our view — do NOT
                        // rotate again (each needless rotation burns a family row and
                        // widens the replay window); retry with the current token.
                        continue;
                    }
                    refreshNow(current != null ? current : tokens);
                    continue; // exactly one retry with the fresh token
                }
            }
            return parseEnvelope(response, path);
        }
        throw sessionInvalid("token still rejected after one refresh + retry: " + path);
    }

    /**
     * T8: authenticated raw-octet-stream POST (file parts). Same 401 policy as
     * {@link #authenticatedRequest} — the envelope semantics are identical, only
     * the request body is binary.
     */
    private JSONObject authenticatedBinaryPost(String path, byte[] bytes) {
        for (int attempt = 0; attempt < 2; attempt++) {
            RestAuthStore.TokenSet tokens = requireTokens(path);
            XoHttp.Response response;
            try {
                response = XoHttp.request(BASE_URL + path, "POST", bytes,
                        "application/octet-stream", tokens.accessToken);
            } catch (Exception e) {
                FileLog.e("RestGateway: transport failure on " + path, e);
                throw new XoTransportException(path + " failed: " + e.getMessage(), e);
            }
            if (response.code == 401 && attempt == 0) {
                String errorCode = envelopeErrorCode(response.body);
                boolean expired = XoApiException.TOKEN_EXPIRED.equals(errorCode)
                        || XoApiException.UNAUTHORIZED.equals(errorCode);
                if (expired) {
                    RestAuthStore.TokenSet current = store.getTokens();
                    if (current != null && !current.accessToken.equals(tokens.accessToken)) {
                        continue; // T7d: foreign refresh already moved past our view
                    }
                    refreshNow(current != null ? current : tokens);
                    continue; // exactly one retry with the fresh token
                }
            }
            return parseEnvelope(response, path);
        }
        throw sessionInvalid("token still rejected after one refresh + retry: " + path);
    }

    /** Valid tokens, proactively refreshed when the clock says they are nearly spent. */
    private RestAuthStore.TokenSet requireTokens(String path) {
        RestAuthStore.TokenSet tokens = store.getTokens();
        if (tokens == null) {
            throw sessionInvalid("no stored tokens for " + path);
        }
        if (tokens.isAccessTokenProbablyExpired()) {
            RestAuthStore.TokenSet fresh = refreshNow(tokens);
            if (fresh != null) {
                tokens = fresh; // null = another thread refreshed; re-read below
            }
            if (tokens == null) {
                tokens = store.getTokens();
                if (tokens == null) {
                    throw sessionInvalid("refresh left no usable tokens for " + path);
                }
            }
        }
        return tokens;
    }

    /**
     * Single-flight refresh. Returns the fresh TokenSet, or null when another
     * thread was already refreshing (caller should re-read tokens and proceed).
     * Throws SESSION_INVALID (family revoked/absent; listener notified) or
     * passes transport/validation errors through.
     */
    private RestAuthStore.TokenSet refreshNow(RestAuthStore.TokenSet known) {
        if (known == null) {
            throw sessionInvalid("refresh requested without tokens");
        }
        if (!store.beginRefresh(known.refreshToken)) {
            awaitForeignRefresh();
            return store.getTokens();
        }
        try {
            JSONObject body = put(new JSONObject(), "refresh_token", known.refreshToken);
            // pre-auth endpoint: no bearer, and NO retry path — refresh cannot recurse
            XoHttp.Response response = httpCall("POST", "auth/refresh.php", body, null);
            JSONObject data = parseEnvelope(response, "auth/refresh.php");
            long expiresAt = nowSeconds() + data.optLong("expires_in", DEFAULT_TOKEN_TTL_SECONDS);
            RestAuthStore.TokenSet fresh = new RestAuthStore.TokenSet(
                    data.getString("access_token"),
                    data.getString("refresh_token"),
                    expiresAt);
            store.endRefresh(known.refreshToken, fresh);
            return fresh;
        } catch (XoApiException e) {
            store.endRefresh(known.refreshToken, null);
            // T10: NO automatic session destruction, EVER. A 401 on refresh
            // (replay detection / family revocation — typically caused by a
            // refresh response lost under VPN) previously wiped the store and
            // kicked the user. Now the tokens STAY: the still-valid access
            // token keeps the app working, and recovery is a manual logout +
            // fresh login (the ONLY session-destruction path is the logout
            // button, wired in MessagesController.performLogout).
            if (e.httpStatus == 401 && e.isGenuineServerRejection()) {
                FileLog.e("RestGateway: refresh rejected by backend (http 401, code " + e.errorCode + ") — tokens kept, no auto logout");
            }
            throw e;
        } catch (XoTransportException e) {
            store.endRefresh(known.refreshToken, null);
            throw e;
        } catch (JSONException e) {
            store.endRefresh(known.refreshToken, null);
            throw new XoApiException(0, XoApiException.MALFORMED_RESPONSE, "refresh body malformed: " + e.getMessage());
        }
    }

    /** Bounded wait while another thread owns the refresh slot. */
    private void awaitForeignRefresh() {
        long deadline = System.currentTimeMillis() + REFRESH_AWAIT_TIMEOUT_MS;
        while (store.isRefreshInFlight() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(REFRESH_AWAIT_SLEEP_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private XoHttp.Response httpCall(String method, String path, JSONObject body, String bearerToken) {
        try {
            String jsonBody = body == null ? null : body.toString();
            return XoHttp.request(BASE_URL + path, method, jsonBody, bearerToken);
        } catch (Exception e) {
            FileLog.e("RestGateway: transport failure on " + path, e);
            throw new XoTransportException(path + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * Parses the v1 envelope; ok → data, failure → XoApiException with backend code.
     * Package-visible + static for the JUnit contract tests (pure function of the
     * response; no instance state) — behavior identical to the original private form.
     */
    static JSONObject parseEnvelope(XoHttp.Response response, String path) {
        String body = response.body == null ? "" : response.body.trim();
        if (body.length() == 0) {
            throw new XoApiException(response.code, XoApiException.MALFORMED_RESPONSE,
                    "empty body from " + path + " (http " + response.code + ")");
        }
        JSONObject json;
        try {
            json = new JSONObject(body);
        } catch (JSONException e) {
            // shared-host HTML error pages (502/503/maintenance) land here — typed, not fatal
            throw new XoApiException(response.code, XoApiException.MALFORMED_RESPONSE,
                    "non-JSON body from " + path + " (http " + response.code + ")");
        }
        if (json.optBoolean("ok", false)) {
            return json;
        }
        JSONObject error = json.optJSONObject("error");
        String code = error == null ? "UNKNOWN" : error.optString("code", "UNKNOWN");
        String message = error == null ? "no error detail (http " + response.code + ")"
                : error.optString("message", "");
        throw new XoApiException(response.code, code, message);
    }

    /** Best-effort error-code read for the 401 retry decision, without envelope commitment. */
    static String envelopeErrorCode(String body) {
        try {
            JSONObject error = new JSONObject(body.trim()).optJSONObject("error");
            return error == null ? null : error.optString("code", null);
        } catch (Exception e) {
            return null;
        }
    }

    /** Persists the token pair returned by verify/refresh; the store stays authoritative. */
    private void persistTokens(JSONObject response) {
        String access = response.optString("access_token", null);
        String refresh = response.optString("refresh_token", null);
        long expiresIn = response.optLong("expires_in", DEFAULT_TOKEN_TTL_SECONDS);
        if (access != null && refresh != null && access.length() > 0 && refresh.length() > 0) {
            store.saveTokens(access, refresh, nowSeconds() + expiresIn);
        } else {
            FileLog.w("RestGateway: response without a token pair, nothing persisted");
        }
    }

    private static TLRPC.TL_user selfUser(JSONObject response) {
        JSONObject user = response.optJSONObject("user");
        if (user == null) {
            throw new XoApiException(200, XoApiException.MALFORMED_RESPONSE, "response lacks the user object");
        }
        try {
            return TlJsonMapper.parseUser(user, true);
        } catch (JSONException e) {
            throw new XoApiException(200, XoApiException.MALFORMED_RESPONSE, "malformed user object: " + e.getMessage());
        }
    }

    private XoApiException sessionInvalid(String why) {
        FileLog.e("RestGateway: session invalid on account " + account + ": " + why);
        SessionInvalidListener listener = sessionInvalidListener;
        if (listener != null) {
            try {
                listener.onSessionInvalid(account);
            } catch (Exception e) {
                FileLog.e("RestGateway: session-invalid listener threw", e);
            }
        }
        // T7d: the T7b auto-performLogout here is deliberately REVERTED. It fired
        // from worker threads while the UI could be mid-login-transition —
        // LaunchActivity.clearFragments() then left an empty fragment stack: the
        // exact "confetti, then BLACK screen, no crash" report. Lifecycle moves
        // belong to the UI layer (via SessionInvalidListener), never to network
        // callbacks. Recovery for a genuinely dead family = manual logout or a
        // fresh login; the poller self-stops and errors surface as typed TL_errors.
        return new XoApiException(401, XoApiException.SESSION_INVALID, why);
    }

    /** Fluent put for statically-built bodies; JSONObject.put is checked but cannot fail on string values. */
    private static JSONObject put(JSONObject json, String key, String value) {
        try {
            json.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for key " + key, e);
        }
        return json;
    }

    /** Same contract as {@link #put} for long values. */
    private static JSONObject putNumber(JSONObject json, String key, long value) {
        try {
            json.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for key " + key, e);
        }
        return json;
    }

    /** Same contract as {@link #put} for boolean values. */
    private static JSONObject putBool(JSONObject json, String key, boolean value) {
        try {
            json.put(key, value);
        } catch (JSONException e) {
            throw new IllegalStateException("static JSON build failed for key " + key, e);
        }
        return json;
    }

    private static long nowSeconds() {
        return System.currentTimeMillis() / 1000L;
    }
}
