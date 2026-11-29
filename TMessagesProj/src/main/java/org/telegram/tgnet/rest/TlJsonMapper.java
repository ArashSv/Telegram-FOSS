package org.telegram.tgnet.rest;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;

/**
 * T3: JSON (docs/API.md v1 object shapes) to TLRPC object mapper.
 *
 * <p>Field mapping follows API.md §10. TLRPC flag bits were read from
 * {@code TLRPC.TL_user.readParams} in this tree (10.14.3), not guessed:
 * first_name = 2, username = 8, phone = 16, self = 1024; id is int64.
 *
 * <p>Deliberate gaps (frozen v1 contract has no equivalent):
 * <ul>
 *   <li>{@code access_hash} stays 0 — no REST notion; serialize bodies remain
 *       intact per plan, we only fill fields for UI/database consumption.</li>
 *   <li>{@code avatar_file_id} is ignored for now — photo stays null, the UI
 *       renders its standard initials placeholder. Wiring comes with file
 *       support (T8).</li>
 *   <li>{@code display_name} lands in {@code first_name} so dialogs render it
 *       directly ("Ali Rezaei" as one name is valid in the Telegram UI).</li>
 * </ul>
 */
public final class TlJsonMapper {

    private TlJsonMapper() {
    }

    /**
     * Public- or self-shaped user JSON to a filled {@link TLRPC.TL_user}.
     *
     * @param self true for responses that carry the self shape (verify / refresh
     *             / me) — sets the self flag so UserConfig treats it as the
     *             current account user
     * @throws JSONException when the JSON is not a usable v1 user object
     */
    public static TLRPC.TL_user parseUser(JSONObject object, boolean self) throws JSONException {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = object.getLong("id");

        String displayName = object.optString("display_name", null);
        if (displayName == null || displayName.length() == 0) {
            displayName = "user" + user.id;
        }
        user.first_name = displayName;
        user.flags |= 2; // first_name present

        Object usernameObj = object.opt("username");
        // T33: explicit JSON null must NOT become the string "null" (the
        // optString trap — org.json's NULL sentinel toString()s to "null"),
        // which would pollute objectsByUsernames with a "null" key.
        if (usernameObj instanceof String) {
            String username = (String) usernameObj;
            if (username.length() > 0) {
                user.username = username;
                user.flags |= 8;
            }
        }
        // T35 hardening: the optString fallback would stringify the JSON null
        // sentinel into the literal "null" (the T33 username trap — phone is
        // served key-absent for public users today, but the contact rule now
        // makes phone-bearing shapes common, so the read must be null-safe).
        Object phoneObj = object.opt("phone");
        String phone = phoneObj instanceof String ? (String) phoneObj : null;
        // T37 defense in depth: a phone that IS the literal "null" (4 chars —
        // the org.json sentinel-stringification artifact) must never enter
        // the user object: it passes every isEmpty() guard and renders as
        // "+null". Treat it as absent.
        if (phone != null && phone.length() > 0 && !"null".equals(phone)) {
            user.phone = phone;
            user.flags |= 16;
        }
        if (self) {
            user.flags |= 1024;
            user.self = true;
            // T86 (v2.12.1): the panel-granted multi-account entitlement
            // rides the self payload (UserMapper::selfJson). Mirror it into
            // the persistent per-user flag store — the account surfaces
            // (XoSpecialAccounts.isMultiAccountAllowedForCurrent) treat it
            // exactly like the legacy +11 1130 wire. Truthy-shape tolerant
            // (same contract as the contact flag above); an older backend
            // that omits the key clears the mirror — correct degradation.
            Object multiObj = object.opt("multi_account");
            boolean multiAccount = (multiObj instanceof Boolean && (Boolean) multiObj)
                    || (multiObj instanceof Number && ((Number) multiObj).intValue() == 1)
                    || (multiObj instanceof String && ("1".equals(multiObj) || "true".equalsIgnoreCase((String) multiObj)));
            XoSpecialAccounts.notePanelEntitlement(user.id, multiAccount);
        }
        // T35: the contact-visibility rule (backend v1.8). When the viewer
        // holds this user as a contact the json carries contact_name (the
        // custom saved name), phone (digits-only — Telegram's PhoneFormat
        // prepends '+', so a '+' here would render as '++98…') and
        // contact=true. contact_name REPLACES first_name: the saved name is
        // what shows everywhere (dialogs, profile title, member lists) — the
        // Telegram contact UX. Explicit-null trap: check instanceof String.
        Object contactNameObj = object.opt("contact_name");
        if (contactNameObj instanceof String) {
            String contactName = ((String) contactNameObj).trim();
            if (contactName.length() > 0) {
                user.first_name = contactName;
                user.flags |= 2;
            }
        }
        Object contactFlag = object.opt("contact");
        // T39: accept every truthy wire form of the contact flag. The backend
        // contract is a strict JSON boolean, but org.json drops the flag
        // silently for any other shape (1, "1", "true") and the profile then
        // renders the "Add to Contacts" affordance for an existing contact.
        boolean contactFlagValue = (contactFlag instanceof Boolean && (Boolean) contactFlag)
                || (contactFlag instanceof Number && ((Number) contactFlag).intValue() == 1)
                || (contactFlag instanceof String && ("1".equals(contactFlag) || "true".equalsIgnoreCase((String) contactFlag)));
        if (contactFlagValue) {
            user.contact = true;
            user.flags |= 2048;
        }
        // Non-self phones are digits-only (ProfileActivity renders "+" + phone);
        // the SELF phone keeps its backend form ("+98…") — build-38 contract.
        if (!self && user.phone != null && user.phone.startsWith("+")) {
            user.phone = user.phone.substring(1);
        }
        // T32: the avatar surface json ({small,big} crop file ids) — the ONLY
        // place a user's profile photo crosses JSON->TL. null keeps the
        // field-proven initials-fallback path (getForUser null-checks photo).
        JSONObject photoJson = object.optJSONObject("photo");
        if (photoJson != null) {
            TLRPC.TL_userProfilePhoto photo = parseUserProfilePhoto(photoJson);
            if (photo != null) {
                user.photo = photo;
                user.flags |= 32; // photo present — serialize contract
            }
        }
        // T32: ImageLocation.getForUser refuses access_hash == 0 (guard before
        // the photo check), so avatars would never render. The backend has no
        // hash concept; plant a stable non-zero value and keep it flag-coherent
        // (bit 0) so the MessagesStorage round-trip preserves it.
        user.access_hash = 1;
        user.flags |= 1;
        // T49 (backend v2.5.0): presence — map the backend status json onto
        // the TL status classes every legacy surface already renders
        // (ChatAvatarContainer/ProfileActivity via formatUserStatus, contacts
        // sorting, ...). Online carries expires (= last_seen + backend
        // window): the UI shows "Online" until it lapses and then falls back
        // to "last seen …" by itself — the crash/lost-session self-heal.
        // Offline carries was_online: formatDateOnline renders the exact
        // "last seen at HH:mm / yesterday / date" the product wants. A null
        // or unknown shape keeps the neutral TL_userStatusEmpty default
        // ("last seen a long time ago") — never a guessed state.
        JSONObject statusJson = object.optJSONObject("status");
        boolean statusPlanted = false;
        if (statusJson != null) {
            if (statusJson.optBoolean("online", false)) {
                int expires = statusJson.optInt("expires", 0);
                if (expires > 0) {
                    TLRPC.TL_userStatusOnline online = new TLRPC.TL_userStatusOnline();
                    online.expires = expires;
                    user.status = online;
                    statusPlanted = true;
                }
            } else {
                int wasOnline = statusJson.optInt("was_online", 0);
                if (wasOnline > 0) {
                    TLRPC.TL_userStatusOffline offline = new TLRPC.TL_userStatusOffline();
                    offline.expires = wasOnline;
                    user.status = offline;
                    statusPlanted = true;
                }
            }
        }
        // null status NPEs in legacy UI paths (UserObject.isOnline and friends);
        // every MTProto-parsed user carries one, so we do too
        if (!statusPlanted) {
            user.status = new TLRPC.TL_userStatusEmpty();
        }
        // T81 (last-seen root fix L2): flag 64 is the TL contract for "status
        // is present". Without it TL_user.serializeToStream DROPS the status
        // from the DB blob while the int status column still gets written —
        // and the read side ignores that column when the blob has no status,
        // so every DB round-trip (restart, cache trim) erased the last seen.
        // Every parsed user now carries a status object AND the flag, so the
        // blob round-trips exactly like an MTProto-parsed user.
        user.flags |= 64;
        return user;
    }

    /** Convenience for {@code users/get.php}-style arrays; entries map as public users. */
    public static ArrayList<TLRPC.TL_user> parseUsers(JSONArray array) throws JSONException {
        ArrayList<TLRPC.TL_user> users = new ArrayList<>();
        if (array != null) {
            for (int a = 0; a < array.length(); a++) {
                users.add(parseUser(array.getJSONObject(a), false));
            }
        }
        return users;
    }

    // ------------------------------------------------------------------ chats & dialogs (T5)

    /**
     * Chat JSON (public shape, API.md §4) to a filled {@link TLRPC.TL_chat}.
     * Only group/channel chats carry a title; private chats are rendered via
     * the peer user instead, so this is only called for group types.
     *
     * <p>photo must be non-null (serialize writes it unconditionally), so it
     * stays {@code TL_chatPhotoEmpty} — the UI renders its initials fallback.
     * {@code role: "creator"} maps to the MTProto creator flag.
     */
    public static TLRPC.TL_chat parseGroupChat(JSONObject chat) throws JSONException {
        TLRPC.TL_chat result = new TLRPC.TL_chat();
        result.id = chat.getLong("id");
        result.title = chat.optString("title", null);
        if (result.title == null || result.title.length() == 0) {
            result.title = "chat" + result.id;
        }
        result.participants_count = chat.optInt("members_count", 0);
        result.date = (int) chat.optLong("created_at", System.currentTimeMillis() / 1000L);
        result.version = 0;
        String role = chat.optString("role", null);
        if ("creator".equals(role)) {
            result.creator = true;
            result.flags |= 1;
        }
        // T36 chat-permission fix: a bare modern TL_chat with null
        // default_banned_rights evaluates as "no right at all" in
        // ChatObject.canUserDoAction for EVERYONE except the creator — that is
        // where the "only admins can chat" state came from. The real server
        // always ships permissive defaults for basic groups: sending is open
        // (backend v1.8 has no send guard), management stays restricted to
        // creator/admin exactly like assertChatAdmin on the backend. Flag bits
        // are planted so the rights survive the MessagesStorage round-trip.
        TLRPC.TL_chatBannedRights defaults = new TLRPC.TL_chatBannedRights();
        defaults.view_messages = false;                      // allowed
        defaults.send_messages = false;                      // allowed
        defaults.send_media = false;                         // allowed
        defaults.send_stickers = false;                      // allowed
        defaults.send_gifs = false;                          // allowed
        defaults.send_polls = false;                         // allowed
        defaults.embed_links = false;                        // allowed
        defaults.change_info = true;                         // creator/admin only
        defaults.invite_users = true;                        // creator/admin only
        defaults.pin_messages = true;                        // creator/admin only
        defaults.until_date = 0;
        defaults.flags = 1024 | 32768 | 131072;              // change_info|invite_users|pin_messages
        result.default_banned_rights = defaults;
        result.flags |= 262144;                              // chat.flags bit for default_banned_rights
        // Promoted admins keep the manage UI the backend already authorizes
        // (edit.php / set-photo.php / add-member.php all allow creator+admin).
        // T40: ban_users joins the set — kick.php grants admins exactly
        // "remove a plain member", and the kick affordances
        // (ChatObject.canBlockUsers → admin_rights.ban_users) need this bit
        // to show at all. flag bit 16 per this tree's TL_chatAdminRights
        // serialization.
        if ("admin".equals(role)) {
            TLRPC.TL_chatAdminRights rights = new TLRPC.TL_chatAdminRights();
            rights.change_info = true;
            rights.invite_users = true;
            rights.pin_messages = true;
            rights.ban_users = true;
            rights.flags = 1 | 32 | 128 | 16;                // change_info|invite_users|pin_messages|ban_users
            result.admin_rights = rights;
            result.flags |= 16384;                           // chat.flags bit for admin_rights
        }
        // T32: group avatar surface — same {small,big} json as users.
        JSONObject photoJson = chat.optJSONObject("photo");
        TLRPC.TL_chatPhoto chatPhoto = photoJson != null ? parseChatPhoto(photoJson) : null;
        result.photo = chatPhoto != null ? chatPhoto : new TLRPC.TL_chatPhotoEmpty();
        return result;
    }

    /**
     * T78 — builds the TL_chat that represents a SECRET chat in the UI.
     *
     * <p>The secret chat is a SEPARATE backend row (its own id, coexisting
     * with the cloud chat of the same user), so it gets its own dialog
     * (dialog_id = -chatId, the chat-id space). Display info comes from the
     * PEER user: name + avatar, with a lock marker in the title so the lock
     * is visible in the chat list, the header and notifications (the
     * "آیکون قفل" requirement) without touching any rendering code.
     */
    public static TLRPC.TL_chat parseSecretChat(JSONObject chat, TLRPC.TL_user peer) throws JSONException {
        TLRPC.TL_chat result = new TLRPC.TL_chat();
        result.id = chat.getLong("id");
        String name = peer != null && peer.first_name != null && peer.first_name.length() > 0
                ? peer.first_name
                : (peer != null && peer.username != null && peer.username.length() > 0 ? peer.username : null);
        if (name == null || name.length() == 0) {
            name = chat.optString("title", null);
        }
        if (name == null || name.length() == 0) {
            name = "chat" + result.id;
        }
        // T78: no emoji lock in the title — the dialog list draws the real
        // Telegram-style lock drawable (DialogCell), the chat header shows the
        // plain peer name, and notifications read like normal dialogs.
        result.title = name;
        result.participants_count = 2;
        result.date = (int) chat.optLong("created_at", System.currentTimeMillis() / 1000L);
        result.version = 0;
        result.creator = true;
        result.flags |= 1;
        // Fully permissive rights — a 2-member secret chat must allow every
        // composer action (same defaults as basic groups above).
        TLRPC.TL_chatBannedRights defaults = new TLRPC.TL_chatBannedRights();
        defaults.view_messages = false;
        defaults.send_messages = false;
        defaults.send_media = false;
        defaults.send_stickers = false;
        defaults.send_gifs = false;
        defaults.send_polls = false;
        defaults.embed_links = false;
        defaults.change_info = true;
        defaults.invite_users = true;
        defaults.pin_messages = true;
        defaults.until_date = 0;
        defaults.flags = 1024 | 32768 | 131072;
        result.default_banned_rights = defaults;
        result.flags |= 262144;
        if (peer != null && peer.photo != null && peer.photo instanceof TLRPC.TL_userProfilePhoto) {
            // mirror the peer's avatar onto the chat so the list/header show
            // the familiar face (volume_id contract identical to groups)
            TLRPC.TL_userProfilePhoto peerPhoto = (TLRPC.TL_userProfilePhoto) peer.photo;
            TLRPC.TL_chatPhoto chatPhoto = new TLRPC.TL_chatPhoto();
            chatPhoto.photo_small = peerPhoto.photo_small;
            chatPhoto.photo_big = peerPhoto.photo_big;
            chatPhoto.dc_id = peerPhoto.dc_id;
            result.photo = chatPhoto;
        } else {
            result.photo = new TLRPC.TL_chatPhotoEmpty();
        }
        return result;
    }

    // ------------------------------------------------------------------ T32: avatar surfaces

    /**
     * Avatar location factory: {@code volume_id = -cropFileId, local_id = 'a'/'c'}.
     * The download route decodes |volume_id| to the CROP file id and the
     * letters are deliberately NOT 's'/'m' (those mean "thumb of the parent"
     * in the dispatcher — an avatar crop is a full file of its own).
     * Storage reload note: TL_userProfilePhoto/TL_chatPhoto reconstruct both
     * slots from photo_id (volume_id = -photo_id), so photo_id is planted with
     * the BIG crop id — after a reload both slots resolve to a real file.
     */
    private static TLRPC.TL_fileLocationToBeDeprecated avatarLocation(long cropFileId, char letter) {
        TLRPC.TL_fileLocationToBeDeprecated location = new TLRPC.TL_fileLocationToBeDeprecated();
        location.volume_id = -cropFileId; // download route decodes |volume_id|
        location.local_id = letter;
        location.dc_id = VIRTUAL_DC;
        return location;
    }

    /**
     * photo json (AvatarService contract: {small:{file_id,...},big:{...}}) to a
     * filled TL_userProfilePhoto; null when the json is degenerate (caller
     * keeps its empty/absent path).
     */
    public static TLRPC.TL_userProfilePhoto parseUserProfilePhoto(JSONObject photoJson) {
        if (photoJson == null) {
            return null;
        }
        JSONObject small = photoJson.optJSONObject("small");
        JSONObject big = photoJson.optJSONObject("big");
        long smallId = small != null ? small.optLong("file_id", 0) : 0;
        long bigId = big != null ? big.optLong("file_id", 0) : 0;
        if (smallId <= 0 || bigId <= 0) {
            return null;
        }
        TLRPC.TL_userProfilePhoto photo = new TLRPC.TL_userProfilePhoto();
        photo.photo_id = bigId; // reload-stable: see avatarLocation javadoc
        photo.photo_small = avatarLocation(smallId, 'a');
        photo.photo_big = avatarLocation(bigId, 'c');
        // T48: two-size durability. (a) dc_id rides the serialized photo so
        // ImageLocation.getForUser/getForChat (photo.dc_id first, fileLocation
        // second) keeps the virtual dc across storage reloads — without it the
        // reload chain loses dc and FileLoadOperation fails outright.
        photo.dc_id = VIRTUAL_DC;
        // (b) remember big->small so a post-reload 'a' request (rebuilt as
        // volume_id = -photo_id = big) still resolves to the 160px crop.
        RestFileBridge.noteAvatarPair(bigId, smallId);
        return photo;
    }

    /** Group-avatar variant of {@link #parseUserProfilePhoto}. */
    public static TLRPC.TL_chatPhoto parseChatPhoto(JSONObject photoJson) {
        if (photoJson == null) {
            return null;
        }
        JSONObject small = photoJson.optJSONObject("small");
        JSONObject big = photoJson.optJSONObject("big");
        long smallId = small != null ? small.optLong("file_id", 0) : 0;
        long bigId = big != null ? big.optLong("file_id", 0) : 0;
        if (smallId <= 0 || bigId <= 0) {
            return null;
        }
        TLRPC.TL_chatPhoto photo = new TLRPC.TL_chatPhoto();
        photo.photo_id = bigId; // reload-stable: see avatarLocation javadoc
        photo.photo_small = avatarLocation(smallId, 'a');
        photo.photo_big = avatarLocation(bigId, 'c');
        // T48: two-size durability — see parseUserProfilePhoto.
        photo.dc_id = VIRTUAL_DC;
        RestFileBridge.noteAvatarPair(bigId, smallId);
        return photo;
    }

    /**
     * TL_photo for the TL_photos_uploadProfilePhoto response: sizes must let
     * ProfileActivity pick "closest to 150" (the small crop) and "closest to
     * 800" (the big crop), with locations the tree copies into its fresh
     * TL_userProfilePhoto. The consumer ALSO renames the local crop file into
     * the small slot's cache path, so the avatar renders without a download.
     */
    public static TLRPC.TL_photo avatarPhoto(JSONObject photoJson, int dateSeconds) {
        if (photoJson == null) {
            return null;
        }
        JSONObject small = photoJson.optJSONObject("small");
        JSONObject big = photoJson.optJSONObject("big");
        long smallId = small != null ? small.optLong("file_id", 0) : 0;
        long bigId = big != null ? big.optLong("file_id", 0) : 0;
        if (smallId <= 0 || bigId <= 0) {
            return null;
        }
        int smallBytes = small != null ? small.optInt("size", 0) : 0;
        int bigBytes = big != null ? big.optInt("size", 0) : 0;
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = bigId;
        photo.access_hash = 0;
        photo.file_reference = new byte[0];
        photo.date = dateSeconds;
        photo.dc_id = VIRTUAL_DC;
        TLRPC.TL_photoSize smallSize = new TLRPC.TL_photoSize();
        smallSize.type = "a";
        smallSize.w = small != null ? Math.max(1, small.optInt("width", 160)) : 160;
        smallSize.h = small != null ? Math.max(1, small.optInt("height", 160)) : 160;
        smallSize.size = Math.max(0, smallBytes);
        smallSize.location = avatarLocation(smallId, 'a');
        photo.sizes.add(smallSize);
        TLRPC.TL_photoSize bigSize = new TLRPC.TL_photoSize();
        bigSize.type = "c";
        bigSize.w = big != null ? Math.max(1, big.optInt("width", 640)) : 640;
        bigSize.h = big != null ? Math.max(1, big.optInt("height", 640)) : 640;
        bigSize.size = Math.max(0, bigBytes);
        bigSize.location = avatarLocation(bigId, 'c');
        photo.sizes.add(bigSize);
        return photo;
    }

    /**
     * Message JSON (API.md §4) to a filled {@link TLRPC.TL_message}.
     *
     * @param account    the owning account — the E2EE decrypt hook is
     *                   per-account (multi-account isolation)
     * @param dialogId   Telegram-space dialog id (peer user id, or -chat_id for groups)
     * @param isGroup    false = private dialog (peer_id is the peer user)
     * @param peerUserId peer of the private dialog (ignored for groups)
     * @param selfId     current account user id — decides the out flag
     * @throws JSONException when the JSON is not a usable v1 message
     */
    public static TLRPC.TL_message parseMessage(int account, JSONObject msg, long dialogId, boolean isGroup,
                                                long peerUserId, long selfId) throws JSONException {
        // T81: holder for the ss-derived file key between the decrypt hook and
        // the media post-processing (Java lambdas/locals cannot cross the gap)
        byte[] e2eeFileKeyHolder = null;
        TLRPC.TL_message message = new TLRPC.TL_message();
        message.id = (int) msg.getLong("id");
        long senderId = msg.getLong("sender_id");
        message.date = (int) msg.optLong("date", System.currentTimeMillis() / 1000L);
        // T48: Android's org.json stringifies the JSON null sentinel as the
        // literal "null" (optString -> "null"), so media messages without a
        // caption rendered a bogus "null" caption everywhere (bubble, viewer,
        // dialog list, notifications). Guard with isNull exactly like the
        // sha256 parse below; the backend also ships "" instead of null now.
        String content = msg.isNull("content") ? null : msg.optString("content", null);
        message.message = content == null ? "" : content;

        // T78: SECRET-chat decrypt hook — the SINGLE JSON→TL boundary. Only
        // SECRET chats (chats.type='secret', chat-space dialog ids) carry
        // envelopes; CLOUD chats are plaintext end to end (the backend
        // encrypts at rest — XOCC1 — and answers plaintext here). The XOSC1
        // scheme is STATELESS: opening an envelope is a pure function of
        // (own private key, envelope, AAD context), so re-parses are
        // deterministic and idempotent — the memo machinery of the ratchet
        // era is gone because nothing can desynchronize anymore.
        //
        // OWN echoes (sender == self) still render from the sent-inner cache
        // recorded at send time (the sender cannot re-open its own GCM
        // output without re-deriving — the cache is the honest path).
        org.json.JSONObject e2eeInner = null;
        // T82: the locked XOSF2 envelope — patched onto the row AFTER
        // parseMedia builds the server-shape media (see below)
        org.telegram.tgnet.rest.e2ee.XoFilePassCrypto.PwEnvelope pwEnvLocked = null;
        final boolean legacyXoe1 = message.message != null
                && message.message.startsWith("XOE1:");
        final boolean secretChat = dialogId < 0
                && org.telegram.tgnet.rest.e2ee.XoSecret.isSecretChatId(account, -dialogId);
        final boolean fileEncrypted = !secretChat && dialogId > 0
                && org.telegram.tgnet.rest.e2ee.XoSecretEnvelope.isFileEnvelope(message.message);
        final boolean fileEncryptedPw = !secretChat && dialogId > 0
                && org.telegram.tgnet.rest.e2ee.XoSecretEnvelope.isFileEnvelope2(message.message);
        if (legacyXoe1 && !secretChat) {
            // Pre-T78 protocol rows in (now) cloud chats: the Signal-era
            // scheme was amputated, these envelopes are undecryptable BY
            // DESIGN. Return null so callers SKIP the row entirely — no
            // permanent lock garbage, no fake text.
            return null;
        }
        if (fileEncryptedPw) {
            // T82: PASSWORD-based encrypted file (XOSF2) in a private cloud
            // chat. The chunk key (CEK) travels ONLY wrapped under the
            // user-typed رمز — parse NEVER has the key unless the row was
            // already unlocked (media keys registered) or the user chose to
            // remember the رمز for this pair. Locked rows render as a
            // placeholder document and wait for the unlock dialog; the
            // download gate refuses their ciphertext until then.
            org.telegram.tgnet.rest.e2ee.XoFilePassCrypto.PwEnvelope env =
                    org.telegram.tgnet.rest.e2ee.XoFilePassCrypto.parse(message.message);
            if (env == null) {
                message.message = "🔒";
            } else {
                final long pairKey = Math.min(selfId, senderId); // canonical pair id
                String inner = null;
                byte[] cek = null;
                if (senderId == selfId) {
                    // own echo: the send pipeline cached the plaintext inner
                    String cached = org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                            .getSentInnerForRender(msg.optLong("id", 0L));
                    if (cached != null) {
                        inner = cached;
                    }
                }
                if (inner == null) {
                    // already unlocked (previous session, own send, heal):
                    // the CEK is in the media-keys store — one tiny GCM, no KDF
                    org.telegram.tgnet.rest.e2ee.XoSecret.MediaMeta mk =
                            org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account).mediaKeysFor(env.fileId);
                    if (mk != null && mk.fileKey != null) {
                        try {
                            inner = new String(org.telegram.tgnet.rest.e2ee.XoFilePassCrypto
                                    .decryptHeader(mk.fileKey, env.headerB64), "UTF-8");
                            cek = mk.fileKey;
                        } catch (Exception e) {
                            inner = null;
                        }
                    }
                }
                if (inner == null) {
                    // still locked: try the remembered رمز for this pair ONCE
                    // (the PBKDF2 cost is paid only while the row is locked;
                    // success registers the media keys so later parses are fast)
                    String remembered = org.telegram.tgnet.rest.e2ee.XoSecretStore.getInstance(account)
                            .chatFilePass(pairKey);
                    if (remembered != null) {
                        try {
                            byte[] candidate = org.telegram.tgnet.rest.e2ee.XoFilePassCrypto
                                    .unwrapCek(env.wrapJson, remembered.toCharArray());
                            String candidateInner = new String(org.telegram.tgnet.rest.e2ee.XoFilePassCrypto
                                    .decryptHeader(candidate, env.headerB64), "UTF-8");
                            org.telegram.tgnet.rest.e2ee.XoSecret.MediaMeta meta =
                                    org.telegram.tgnet.rest.e2ee.XoSecret.parseMediaMeta(
                                            new org.json.JSONObject(candidateInner));
                            if (meta != null) {
                                cek = candidate;
                                inner = candidateInner;
                                org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                                        .noteMediaKeys(env.fileId, meta);
                                org.telegram.tgnet.rest.e2ee.XoSecretStore.getInstance(account)
                                        .clearPwLockedFile(env.fileId);
                            }
                        } catch (Exception e) {
                            // remembered رمز does not open THIS file (it was sent
                            // with a different one) — stay locked, prompt on tap
                        }
                    }
                }
                if (inner != null) {
                    try {
                        e2eeInner = new org.json.JSONObject(inner);
                        String cap = e2eeInner.isNull("cap") ? "" : e2eeInner.optString("cap", "");
                        message.message = cap;
                    } catch (org.json.JSONException e) {
                        message.message = "";
                    }
                    if (message.params == null) {
                        message.params = new java.util.HashMap<>();
                    }
                    message.params.put("xoF2", "1");
                    message.params.put("xoF2unlocked", "1");
                } else {
                    // LOCKED: placeholder document + the envelope rides the
                    // params for the unlock dialog (params serialize to storage,
                    // so the row survives restarts and heals from the store).
                    // The media patch itself happens AFTER parseMedia below.
                    if (message.params == null) {
                        message.params = new java.util.HashMap<>();
                    }
                    message.params.put("xoF2", "1");
                    message.params.put("xoF2Env", message.message);
                    message.message = "";
                    pwEnvLocked = env;
                }
            }
        } else if (fileEncrypted) {
            // T81: ENCRYPTED-FILE envelope in a private cloud chat (XOSF1).
            // The chunk file key is NOT transported — it is derived from the
            // static-static DH of the two registered identities (the ONE
            // symmetric key both sides already exchanged). Own echoes render
            // from the sent-inner cache recorded at send time; peer rows open
            // with the same ECIES machinery under the XOSF1 wire family.
            // T87: envelope captured for the poison-retention below.
            final String xosf1Envelope = message.message;
            final String inner;
            final byte[] derivedFileKey;
            if (senderId == selfId) {
                String cached = org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                        .getSentInnerForRender(msg.optLong("id", 0L));
                if (cached != null) {
                    inner = cached;
                    derivedFileKey = org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                            .deriveFileKeyForPeerCached(dialogId);
                } else {
                    inner = null;
                    derivedFileKey = null;
                }
            } else {
                org.telegram.tgnet.rest.e2ee.XoSecret.OpenedMedia opened =
                        org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                                .decryptMediaFromPeer(dialogId, senderId, message.message);
                inner = opened != null ? opened.inner : null;
                derivedFileKey = opened != null ? opened.fileKey : null;
            }
            if (inner != null) {
                try {
                    e2eeInner = new org.json.JSONObject(inner);
                    String type = e2eeInner.optString("t", "t");
                    String text = e2eeInner.optString("x", "");
                    if ("m".equals(type)) {
                        String cap = e2eeInner.isNull("cap") ? "" : e2eeInner.optString("cap", "");
                        message.message = cap;
                    } else {
                        message.message = text;
                    }
                } catch (org.json.JSONException e) {
                    message.message = "";
                }
            }
            if (e2eeInner == null) {
                message.message = "🔒";
                // T87: retain the envelope — the poison must stay curable
                // (same contract as the XOSC1 branch below).
                if (message.params == null) {
                    message.params = new java.util.HashMap<>();
                }
                message.params.put("xoS1Env", xosf1Envelope);
                message.params.put("xoS1Locked", "1");
                org.telegram.tgnet.rest.e2ee.XoE2eeLog.event(account, "xosf1.parse.poison", senderId, "chat=" + dialogId);
            }
            // T82: plant a params marker for the predicates — the message text
            // above may have been replaced by the caption, so the envelope-text
            // check alone misses parsed rows (the forward/edit guards).
            if (message.params == null) {
                message.params = new java.util.HashMap<>();
            }
            message.params.put("xoEncFile", "1");
            // the derived key rides in e2eeFileKey — consumed by the media
            // post-processing below (parseMediaMeta ss variant)
            e2eeFileKeyHolder = derivedFileKey;
        } else if (secretChat && org.telegram.tgnet.rest.e2ee.XoSecretEnvelope.isEnvelope(message.message)) {
            // T87: capture the envelope BEFORE any mutation — if decryption
            // fails below, the row keeps its recovery source in params
            // (xoS1Env + the xoS1Locked marker) instead of becoming a
            // permanently poisoned "🔒" row: storage reloads re-run
            // healXosc1Row from the retained envelope.
            final String xosc1Envelope = message.message;
            final String inner;
            if (senderId == selfId) {
                inner = org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                        .getSentInnerForRender(msg.optLong("id", 0L));
            } else {
                inner = org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                        .decryptFromPeer(-dialogId, senderId, message.message);
            }
            if (inner != null) {
                try {
                    e2eeInner = new org.json.JSONObject(inner);
                    String type = e2eeInner.optString("t", "t");
                    String text = e2eeInner.optString("x", "");
                    if ("m".equals(type)) {
                        // media envelope: the caption (if any) becomes the text
                        String cap = e2eeInner.isNull("cap") ? "" : e2eeInner.optString("cap", "");
                        message.message = cap;
                    } else {
                        message.message = text;
                    }
                } catch (org.json.JSONException e) {
                    message.message = "";
                }
            } else {
                message.message = "🔒";
                // T87: retain the envelope — the poison must stay curable.
                // The piggyback codec (TLRPC.Message.writeAttachPath, gated on
                // xoS1Env) carries these params through every storage
                // round-trip; the MessageObject constructor heal re-runs
                // healXosc1Row from them on every reload.
                if (message.params == null) {
                    message.params = new java.util.HashMap<>();
                }
                message.params.put("xoS1Env", xosc1Envelope);
                message.params.put("xoS1Locked", "1");
                // T87: the T82 predicate marker plants here too (forward/edit
                // guards keep working on poisoned secret rows, same as XOSF2)
                message.params.put("xoEncFile", "1");
                org.telegram.tgnet.rest.e2ee.XoE2eeLog.event(account, "secret.parse.poison", senderId, "chat=" + (-dialogId));
            }
        }

        message.from_id = new TLRPC.TL_peerUser();
        message.from_id.user_id = senderId;
        message.flags |= 256; // MESSAGE_FLAG_HAS_FROM_ID — always present in v1

        if (isGroup) {
            message.peer_id = new TLRPC.TL_peerChat();
            message.peer_id.chat_id = -dialogId; // dialog id = -chat_id by convention
        } else {
            message.peer_id = new TLRPC.TL_peerUser();
            message.peer_id.user_id = peerUserId;
        }
        message.out = senderId == selfId;
        if (message.out) {
            message.flags |= 2;
        }

        // Reply contract (T11): the ONLY place reply metadata crosses JSON->TL.
        // TL_messageReplyHeader serializes reply_to_msg_id ONLY under its own
        // flag 16 (see TLRPC.TL_messageReplyHeader.serializeToStream) — without
        // that bit the header round-trips through MessagesStorage EMPTY, which
        // is why replies rendered live but vanished after a history/storage
        // reload. Every header we emit must therefore be flag-coherent.
        long replyTo = msg.optLong("reply_to_id", 0L);
        if (replyTo > 0) {
            TLRPC.TL_messageReplyHeader header = new TLRPC.TL_messageReplyHeader();
            header.flags |= 16; // REPLY_HEADER_FLAG_HAS_MSG_ID — mandatory for serialization
            header.reply_to_msg_id = (int) replyTo;
            message.reply_to = header;
            message.flags |= 8; // MESSAGE_FLAG_HAS_REPLY
        }

        // T38/13: edited_at -> edit_date (flag 32768, MESSAGE_FLAG_HAS_EDIT_DATE).
        // Without the flag bit the serialization round-trip drops it and the
        // chat never shows the "(edited)" marker.
        long editedAt = msg.optLong("edited_at", 0L);
        if (editedAt > 0) {
            message.edit_date = (int) editedAt;
            message.flags |= 32768;
        }

        // T56: album grouping. The backend assigns one 64-bit group id per
        // album request (send-multi) / preserved per forwarded album and
        // echoes it on every member row — string on the wire (the value is a
        // full 64-bit long). Flag 131072 (MESSAGE_FLAG_HAS_GROUP_ID) must ride
        // along or the MessagesStorage round-trip drops it (T11 lesson).
        if (!msg.isNull("group_id")) {
            String groupIdStr = msg.optString("group_id", null);
            long groupId = groupIdStr == null ? 0L : Utilities.parseLong(groupIdStr);
            if (groupId == 0L && groupIdStr != null) {
                try {
                    groupId = Long.parseLong(groupIdStr.trim());
                } catch (NumberFormatException ignore) {
                }
            }
            if (groupId != 0L) {
                message.grouped_id = groupId;
                message.flags |= 131072;
            }
        }

        // T56: forward metadata — the "Forwarded from X" header. Flag-coherent
        // like every header here: from_id needs bit 1, channel_post bit 4,
        // from_name bit 32, and the message itself MESSAGE_FLAG_FWD (4) or the
        // storage round-trip drops the whole block.
        JSONObject fwdJson = msg.optJSONObject("fwd");
        if (fwdJson != null) {
            TLRPC.TL_messageFwdHeader header = new TLRPC.TL_messageFwdHeader();
            boolean any = false;
            long fwdUserId = fwdJson.optLong("from_user_id", 0L);
            long fwdChatId = fwdJson.optLong("from_chat_id", 0L);
            if (fwdChatId > 0) {
                header.from_id = new TLRPC.TL_peerChat();
                header.from_id.chat_id = fwdChatId;
                header.flags |= 1;
                any = true;
            } else if (fwdUserId > 0) {
                header.from_id = new TLRPC.TL_peerUser();
                header.from_id.user_id = fwdUserId;
                header.flags |= 1;
                any = true;
            }
            String fwdName = fwdJson.isNull("from_name") ? null : fwdJson.optString("from_name", null);
            if (fwdName != null && !fwdName.isEmpty()) {
                header.from_name = fwdName;
                header.flags |= 32;
                any = true;
            }
            long fwdMsgId = fwdJson.optLong("msg_id", 0L);
            if (fwdMsgId > 0) {
                header.channel_post = (int) fwdMsgId;
                header.flags |= 4;
                any = true;
            }
            long fwdDate = fwdJson.optLong("date", 0L);
            if (fwdDate > 0) {
                header.date = (int) fwdDate;
                any = true;
            }
            if (any) {
                message.fwd_from = header;
                message.flags |= 4; // MESSAGE_FLAG_FWD
            }
        }

        // media must never be null (legacy UI paths deref it) and must stay
        // coherent with the flag bit so storage round-trips survive
        JSONObject mediaJson = msg.optJSONObject("media");
        message.media = parseMedia(mediaJson, message.date);
        message.flags |= 512;
        message.dialog_id = dialogId;

        // T82: locked XOSF2 placeholder — the REAL name/mime/dimensions live
        // inside the encrypted header, so the visible document stays opaque
        // (octet-stream, placeholder name) until the رمز unlocks the row.
        if (pwEnvLocked != null) {
            org.telegram.tgnet.rest.e2ee.XoSecretStore.getInstance(account)
                    .notePwLockedFile(pwEnvLocked.fileId);
            if (message.media instanceof TLRPC.TL_messageMediaDocument
                    && ((TLRPC.TL_messageMediaDocument) message.media).document instanceof TLRPC.TL_document) {
                TLRPC.TL_document doc = (TLRPC.TL_document) ((TLRPC.TL_messageMediaDocument) message.media).document;
                if (doc.mime_type == null || doc.mime_type.length() == 0) {
                    doc.mime_type = "application/octet-stream";
                }
                TLRPC.TL_documentAttributeFilename nameAttr = new TLRPC.TL_documentAttributeFilename();
                nameAttr.file_name = org.telegram.messenger.LocaleController
                        .getString(org.telegram.messenger.R.string.XoFilePassPlaceholder);
                doc.attributes.add(nameAttr);
            }
        }

        // T78: media envelope post-processing — for kind='e2ee' rows the
        // decrypted payload carries the REAL mime/name/dimensions/caption
        // (the server row is opaque octet-stream). Rebuild the media shape
        // from the plaintext metadata and register the media keys for the
        // download-decrypt step. Caption was already applied above.
        if (e2eeInner != null && "m".equals(e2eeInner.optString("t", ""))) {
            try {
                org.telegram.tgnet.rest.e2ee.XoSecret.MediaMeta meta = e2eeFileKeyHolder != null
                        ? org.telegram.tgnet.rest.e2ee.XoSecret.parseMediaMeta(e2eeInner, e2eeFileKeyHolder)
                        : org.telegram.tgnet.rest.e2ee.XoSecret.parseMediaMeta(e2eeInner);
                if (meta != null) {
                    long fileId = mediaJson != null ? mediaJson.optLong("file_id", 0) : 0;
                    org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account).noteMediaKeys(fileId, meta);
                    long thumbFileId = mediaJson != null ? mediaJson.optLong("thumb_file_id", 0) : 0;
                    if (thumbFileId > 0 && meta.thumbKey != null) {
                        org.telegram.tgnet.rest.e2ee.XoSecret.MediaMeta tm =
                                new org.telegram.tgnet.rest.e2ee.XoSecret.MediaMeta();
                        tm.fileKey = meta.thumbKey;
                        tm.chunkSize = meta.chunkSize;
                        tm.thumbEncrypted = true;
                        tm.thumbFileId = meta.thumbFileId;
                        org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account).noteMediaKeys(thumbFileId, tm);
                    }
                    message.media = rebuildE2eeMedia(meta, mediaJson, message.date);
                }
            } catch (Exception e) {
                FileLog.e("TlJsonMapper: e2ee media patch failed", e);
            }
        }

        // T33: the REST pipeline carries no message entities, so @mentions were
        // never tappable. Detect Telegram-style handles client-side and plant
        // TL_messageEntityMention entries (offsets/lengths are UTF-16 code
        // units — Java String indexes already are). The HAS_ENTITIES flag bit
        // must ride along or MessagesStorage round-trips silently drop the
        // list — same lesson as the T11 reply-header flag.
        ArrayList<TLRPC.TL_messageEntityMention> mentions = detectMentions(message.message);
        if (!mentions.isEmpty()) {
            message.entities.addAll(mentions);
            message.flags |= 128;
        }
        return message;
    }

    /** Telegram-style handle: '@' + 5..32 of [A-Za-z0-9_], boundary-checked. */
    private static final java.util.regex.Pattern MENTION_PATTERN =
            java.util.regex.Pattern.compile("@[A-Za-z0-9_]{5,32}");

    /**
     * Client-side @mention detection over UTF-16 offsets.
     *
     * Boundary rules keep e-mail fragments ("a@user_x") and sub-strings
     * ("x@user_y") out; a greedy over-match past the real handle (a 33+ char
     * token) is rejected by the trailing-boundary check, matching Telegram's
     * no-mention-at-all behavior for impossible handles.
     */
    public static ArrayList<TLRPC.TL_messageEntityMention> detectMentions(String text) {
        ArrayList<TLRPC.TL_messageEntityMention> out = new ArrayList<>();
        if (text == null || text.length() < 6 || text.indexOf('@') < 0) {
            return out;
        }
        java.util.regex.Matcher matcher = MENTION_PATTERN.matcher(text);
        while (matcher.find()) {
            int start = matcher.start();
            int end = matcher.end();
            if (start > 0) {
                char prev = text.charAt(start - 1);
                if (prev == '@' || prev == '_' || Character.isLetterOrDigit(prev)) {
                    continue;
                }
            }
            if (end < text.length()) {
                char next = text.charAt(end);
                if (next == '_' || Character.isLetterOrDigit(next)) {
                    continue;
                }
            }
            TLRPC.TL_messageEntityMention entity = new TLRPC.TL_messageEntityMention();
            entity.offset = start;
            entity.length = end - start;
            out.add(entity);
        }
        return out;
    }

    // ------------------------------------------------------------------ media (T8d)

    /** PhotoSize type letters this mapper plants; shared with the download-route resolver. */
    public static final String PHOTO_SIZE_FULL = "x";
    public static final String PHOTO_SIZE_THUMB = "s";
    /**
     * T28: the chat BUBBLE size. It points at the SAME small thumb bytes as
     * {@link #PHOTO_SIZE_THUMB} but carries nominal dims capped at
     * {@link #BUBBLE_MAX_SIDE} so the tree's "smallest size that fits the view"
     * picker selects it for message bubbles. Before this letter existed, the
     * only entry big enough for a bubble was PHOTO_SIZE_FULL — every photo
     * bubble downloaded the FULL original (the "thumbnails are way too heavy"
     * field report). Full-screen still picks PHOTO_SIZE_FULL.
     */
    public static final String PHOTO_SIZE_BUBBLE = "m";
    /** Nominal long-side cap for the bubble size (720p-class hint). */
    private static final int BUBBLE_MAX_SIDE = 720;

    /**
     * Virtual datacenter id planted on every synthetic Photo, Document and
     * PhotoSize location (v1.2 contract correction — the root cause of the
     * "progress bar never moves" media-download outage, both accounts).
     *
     * <p>MTProto media is addressable per-DC, and this tree treats
     * {@code dc_id == 0} as "not a downloadable object" in four independent
     * places, every one verified in-tree while debugging the outage:
     * <ul>
     *   <li>{@code FileLoadOperation.start()} — {@code datacenterId == 0}
     *       calls {@code onFail(true, 0)} BEFORE any network request, in BOTH
     *       branches (volume-id branch :919, id branch :942). Every download
     *       of every media type died here instantly and silently: no bytes,
     *       no progress, no error, no timeout — exactly the field report;</li>
     *   <li>{@code ImageLocation.getKey()} :405 — {@code document.dc_id == 0}
     *       yields a null key, so {@code ImageLocation.getForDocument(document)}
     *       locations never even enter the ImageLoader pipeline;</li>
     *   <li>{@code MessageObject.isEditingMedia()} :8215 —
     *       {@code document.dc_id == 0} reports true for every document
     *       message (wrong edit-state semantics);</li>
     *   <li>{@code ImageReceiver} :599 — the document-preview path refuses
     *       {@code dc_id == 0} documents.</li>
     * </ul>
     * The value itself is irrelevant under the REST layer — the T5 hook
     * ignores {@code datacenterId} end-to-end — so 1 (the canonical "first
     * DC") is safe and keeps document cache keys ({@code dc_id}
     * + "_" + id) stable.
     *
     * <p>Durability note: {@code TL_fileLocationToBeDeprecated} does NOT
     * serialize {@code dc_id} — after a MessagesStorage reload the location
     * dc reverts to 0 and {@code ImageLocation.getForPhoto} falls back to
     * {@code photo.dc_id}. {@code TL_photo} and {@code TL_document} DO
     * serialize {@code dc_id}, so the durable value lives on the parents;
     * locations are planted too for in-memory coherence.
     */
    public static final int VIRTUAL_DC = 1;
    /**
     * T47 — sentinel access_hash for REST-mapped GIF documents. Every real
     * Telegram document carries a non-zero access_hash; the tree reads it as
     * "this file already lives on the server". With the sentinel, re-sending
     * a saved gif (emoji-panel GIF tab tap, sendSticker -> sendMessage type 7)
     * takes the by-reference TL_inputMediaDocument branch
     * (SendMessagesHelper ~:4592) instead of the upload branch — which, for a
     * server-resident document with no local file, used to schedule
     * FileUploadOperation("") and FAIL the message. RestDispatcher.handleSendMedia
     * maps TL_inputMediaDocument straight to messages/send.php {media_file_id}
     * (alreadyBackend — no finalize, no re-upload, the Telegram semantics).
     * GIFs only: every other document kind keeps access_hash = 0 so its
     * upload behavior is byte-for-byte unchanged.
     */
    public static final long GIF_ACCESS_HASH_SENTINEL = 1L;
    /** Server thumb cap (FilesController::makeThumbnail) — mirrored for local layout hints.
     * v2.3.1: 320 -> 240 (nominal 's' dims hint only; bubble 'm' stays BUBBLE_MAX_SIDE). */
    private static final int THUMB_MAX_SIDE = 240;

    /**
     * v1.1 media JSON (MessageMapper join: file_id/mime_type/size/name/kind/
     * width/height/duration/thumb_file_id) to a flag-coherent MessageMedia.
     * Never returns null — degenerate input degrades to {@code TL_messageMediaEmpty}
     * (parse failures must never lose the message; PHASE3_PLAN.md §8).
     *
     * <p>Synthetic location contract (the pivot of the download route): every
     * planted PhotoSize carries {@code TL_fileLocationToBeDeprecated{volume_id =
     * -parentFileId, local_id = type letter}} — byte-identical to what the
     * tree's PhotoSize factory reconstructs after a MessagesStorage reload
     * ({@code volume_id = -photo_id}, T11 flag-coherence lesson applied to
     * locations). The dispatcher decodes {@code |volume_id|} and — for thumb
     * letters — resolves the separate thumb file via a cached metadata lookup.
     *
     * <p>Photos (kind=image) render as TL_messageMediaPhoto with a thumb +
     * full size; everything else is a TL_messageMediaDocument (video, audio,
     * voice notes, "send as file" images — the tree's own semantics), with
     * attributes rebuilt so the UI renders the right bubble.
     */
    public static TLRPC.MessageMedia parseMedia(JSONObject mediaJson, int messageDate) {
        if (mediaJson == null) {
            return new TLRPC.TL_messageMediaEmpty();
        }
        long fileId = mediaJson.optLong("file_id", 0);
        if (fileId <= 0) {
            return new TLRPC.TL_messageMediaEmpty();
        }
        String kind = mediaJson.optString("kind", null);
        String mime = mediaJson.optString("mime_type", null);
        if (mime == null || mime.length() == 0) {
            mime = "application/octet-stream";
        }
        long size = Math.max(0, mediaJson.optLong("size", 0));
        int width = mediaJson.optInt("width", 0);
        int height = mediaJson.optInt("height", 0);
        int duration = mediaJson.optInt("duration", 0);
        long thumbFileId = mediaJson.optLong("thumb_file_id", 0);

        // T29: the media json IS the server's attestation of the file's size and
        // sha256 — feed the download-integrity index so every later range
        // request for this file is clamped at the true EOF and the assembled
        // download is verified against these exact values before "success".
        RestFileBridge.noteFileMeta(fileId, size,
                mediaJson.isNull("sha256") ? null : mediaJson.optString("sha256", null));

        // T42: GIFs must resolve to an ANIMATED DOCUMENT, never a still photo.
        // The backend stamps kind='gif' (v2.3 for image/gif; v2.4 for muted MP4
        // via the as_gif finalize flag) — and older rows may carry kind='image'
        // with mime image/gif — both routes land in documentMedia, which plants
        // TL_documentAttributeAnimated. The photo branch below must never see a
        // gif (before this fix, a gif with detected dimensions rendered as a
        // STATIC photo — the reported "gif looks dead" class).
        // T46: the mapper keeps the REAL mime — a v2.4 gif row may legitimately
        // be video/mp4 (Telegram's canonical GIF shape); clobbering it to
        // image/gif (the T42 behavior) would strip the video context the tree
        // needs to classify the message as a GIF and stream it.
        if ("gif".equals(kind) || "image/gif".equals(mime)) {
            String docMime = mime != null && mime.startsWith("video/") ? mime : "image/gif";
            return documentMedia(fileId, docMime, size, mediaJson.optString("name", null),
                    kind, width, height, duration, thumbFileId, messageDate);
        }
        if ("image".equals(kind) && width > 0 && height > 0) {
            return photoMedia(fileId, size, width, height, thumbFileId, messageDate);
        }
        return documentMedia(fileId, mime, size, mediaJson.optString("name", null),
                kind, width, height, duration, thumbFileId, messageDate);
    }

    /**
     * T75 — the uploadMedia answer for an ENCRYPTED (opaque) file row. The
     * server row carries kind='e2ee' + octet-stream with no dimensions (the
     * real metadata never leaves the device), which plain parseMedia maps to
     * a document — but the ALBUM contract requires the response media shape
     * to equal the request item's family (a photo item must come back as
     * TL_messageMediaPhoto, or SendMessagesHelper.uploadMultiMedia marks the
     * whole group as error). The dispatcher passes the REQUEST family here.
     * Only the ids are consumed by the caller; dimensions are irrelevant in
     * this step (the message rows are built from the send-multi response).
     */
    public static TLRPC.MessageMedia parseMediaE2ee(JSONObject fileJson, int messageDate, boolean requestWasPhoto) {
        if (fileJson == null) {
            return new TLRPC.TL_messageMediaEmpty();
        }
        long fileId = fileJson.optLong("file_id", 0);
        if (fileId <= 0) {
            return new TLRPC.TL_messageMediaEmpty();
        }
        long size = Math.max(0, fileJson.optLong("size", 0));
        RestFileBridge.noteFileMeta(fileId, size,
                fileJson.isNull("sha256") ? null : fileJson.optString("sha256", null));
        if (requestWasPhoto) {
            return photoMedia(fileId, size, 1, 1, 0, messageDate);
        }
        return documentMedia(fileId, "application/octet-stream", size, null, "e2ee",
                0, 0, 0, 0, messageDate);
    }

    /** Photo with one thumb + one full size, both located on the photo id (factory-consistent). */
    private static TLRPC.MessageMedia photoMedia(long fileId, long size, int width, int height,
                                                 long thumbFileId, int messageDate) {
        TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
        media.flags |= 1; // photo present — serialize contract (readParams expects flag 1)
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = fileId;
        photo.access_hash = 0;
        photo.file_reference = new byte[0];
        photo.date = messageDate > 0 ? messageDate : (int) (System.currentTimeMillis() / 1000L);
        photo.dc_id = VIRTUAL_DC; // durable across storage reload (TL_photo serializes dc_id) — see VIRTUAL_DC javadoc
        if (thumbFileId > 0) {
            int[] dims = thumbDims(width, height);
            photo.sizes.add(photoSize(PHOTO_SIZE_THUMB, dims[0], dims[1], 0, fileId));
            // T28: bubble-size entry backed by the SAME thumb bytes — see the
            // PHOTO_SIZE_BUBBLE javadoc. Without it the bubble picker falls
            // through to the full original.
            double bubbleScale = Math.min(1.0, BUBBLE_MAX_SIDE / (double) Math.max(1, Math.max(width, height)));
            photo.sizes.add(photoSize(PHOTO_SIZE_BUBBLE,
                    Math.max(1, (int) Math.round(width * bubbleScale)),
                    Math.max(1, (int) Math.round(height * bubbleScale)), 0, fileId));
        }
        photo.sizes.add(photoSize(PHOTO_SIZE_FULL, width, height, (int) Math.min(size, Integer.MAX_VALUE), fileId));
        media.photo = photo;
        return media;
    }

    /** One TL_photoSize with the factory-consistent synthetic location. */
    private static TLRPC.TL_photoSize photoSize(String type, int w, int h, int size, long parentFileId) {
        TLRPC.TL_photoSize photoSize = new TLRPC.TL_photoSize();
        photoSize.type = type;
        photoSize.w = Math.max(1, w);
        photoSize.h = Math.max(1, h);
        photoSize.size = Math.max(0, size);
        TLRPC.TL_fileLocationToBeDeprecated location = new TLRPC.TL_fileLocationToBeDeprecated();
        location.volume_id = -parentFileId; // download route decodes |volume_id|
        location.local_id = type.charAt(0);
        location.dc_id = VIRTUAL_DC; // in-memory coherence only — this class does not serialize dc_id
        photoSize.location = location;
        return photoSize;
    }

    /** Document-shaped media: video, audio/voice, gif, generic files, image-as-file. */
    private static TLRPC.MessageMedia documentMedia(long fileId, String mime, long size, String name,
                                                    String kind, int width, int height, int duration,
                                                    long thumbFileId, int messageDate) {
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.flags |= 1; // document present
        TLRPC.TL_document document = new TLRPC.TL_document();
        document.id = fileId;
        document.file_reference = new byte[0];
        document.date = messageDate > 0 ? messageDate : (int) (System.currentTimeMillis() / 1000L);
        document.mime_type = mime;
        document.size = size;
        document.dc_id = VIRTUAL_DC; // durable across storage reload (TL_document serializes dc_id) — see VIRTUAL_DC javadoc
        if (thumbFileId > 0) {
            document.flags |= 1; // thumbs vector present
            int[] dims = thumbDims(width > 0 ? width : 320, height > 0 ? height : 320);
            TLRPC.TL_photoSize thumb = photoSize(PHOTO_SIZE_THUMB, dims[0], dims[1], 0, fileId);
            thumb.location.local_id = 1000 + thumb.type.charAt(0); // document-thumb factory convention
            document.thumbs.add(thumb);
        }
        if (name != null && name.length() > 0) {
            TLRPC.TL_documentAttributeFilename filename = new TLRPC.TL_documentAttributeFilename();
            filename.file_name = name;
            document.attributes.add(filename);
        }
        // T46: the animated attribute is independent of the mime family — a
        // Telegram GIF is a MUTED MP4 carrying BOTH the animated flag (loop,
        // silent, GIF badge) and the video attribute (duration + dimensions,
        // keeps MessageObject.isNewGifDocument true => TYPE_GIF). Legacy
        // image/gif rows keep exactly the T42 shape (animated only).
        boolean animatedGif = "gif".equals(kind) || "image/gif".equals(mime);
        if (animatedGif) {
            document.attributes.add(new TLRPC.TL_documentAttributeAnimated());
            // T47: the sentinel makes tab-tap resends a by-reference send
            // (see GIF_ACCESS_HASH_SENTINEL) — saved gifs are server-resident.
            document.access_hash = GIF_ACCESS_HASH_SENTINEL;
        }
        boolean isVoice = mime.startsWith("audio/ogg");
        if (mime.startsWith("video/") || "video".equals(kind)) {
            TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
            video.duration = Math.max(0.5, duration > 0 ? duration : 1);
            video.w = Math.max(1, width);
            video.h = Math.max(1, height);
            document.attributes.add(video);
        } else if (mime.startsWith("audio/")) {
            TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
            audio.duration = Math.max(1, duration);
            if (isVoice) {
                audio.flags |= 1024; // voice note bit — serialize contract
                audio.voice = true;
                media.flags |= 256; // media.voice — the UI's voice-bubble selector
            }
            document.attributes.add(audio);
        } else if (!animatedGif && "image".equals(kind) && width > 0 && height > 0) {
            // image sent as file: keep dimensions so the gallery preview renders
            TLRPC.TL_documentAttributeImageSize imageSize = new TLRPC.TL_documentAttributeImageSize();
            imageSize.w = width;
            imageSize.h = height;
            document.attributes.add(imageSize);
        }
        media.document = document;
        return media;
    }

    /** Longest side scaled to the server's thumb cap (layout hint only). */
    private static int[] thumbDims(int width, int height) {
        int w = Math.max(1, width);
        int h = Math.max(1, height);
        double scale = Math.min(1.0, THUMB_MAX_SIDE / (double) Math.max(w, h));
        return new int[]{Math.max(1, (int) Math.round(w * scale)), Math.max(1, (int) Math.round(h * scale))};
    }

    /**
     * Full {@code /chats/list.php} answer to a {@link TLRPC.TL_messages_dialogs}
     * container — the exact class MessagesController casts the
     * TL_messages_getDialogs response to (MessagesController.java:10881).
     *
     * <p>Dialog ids follow Telegram semantics: peer user id for private, -chat_id
     * for groups. {@code read_inbox_max_id} is estimated from unread_count because
     * the v1 chat shape carries no read cursors; the value only positions the
     * "unread" divider and heals as soon as the user opens the chat.
     *
     * @param index chat index warmed with every scanned chat (peer<->chat_id map)
     */
    public static TLRPC.TL_messages_dialogs parseDialogs(int account, JSONArray chatsJson, long selfId, RestChatIndex index) {
        TLRPC.TL_messages_dialogs container = new TLRPC.TL_messages_dialogs();
        RestChatIndex.ScanResult scan = index.scanChats(chatsJson);
        container.users.addAll(scan.users);
        container.chats.addAll(scan.chats);
        if (chatsJson != null) {
            for (int a = 0; a < chatsJson.length(); a++) {
                JSONObject chat = chatsJson.optJSONObject(a);
                if (chat == null) {
                    continue;
                }
                try {
                    long chatId = chat.getLong("id");
                    boolean isGroup = !"private".equals(chat.optString("type", "private"));
                    TLRPC.TL_user peer = scan.userByChat.get(chatId);
                    if (!isGroup && peer == null) {
                        continue; // malformed entry — no peer to address the dialog by
                    }
                    long dialogId = isGroup ? -chatId : peer.id;

                    TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
                    dialog.id = dialogId;
                    if (isGroup) {
                        dialog.peer = new TLRPC.TL_peerChat();
                        dialog.peer.chat_id = chatId;
                    } else {
                        dialog.peer = new TLRPC.TL_peerUser();
                        dialog.peer.user_id = peer.id;
                    }
                    dialog.unread_count = chat.optInt("unread_count", 0);
                    dialog.notify_settings = new TLRPC.TL_peerNotifySettings();

                    // T56: per-user dialog pin (backend v2.7.0 chats/list.php).
                    // pinned_order = pinned_at unix ts; the client comparator
                    // sorts pinned first + pinnedNum DESC, so the newest pin
                    // (largest order) lands on top — exactly Telegram's
                    // "new pin goes above the others" behavior.
                    if (chat.optInt("pinned", 0) != 0) {
                        dialog.pinned = true;
                        dialog.pinnedNum = chat.optInt("pinned_order", 1);
                        if (dialog.pinnedNum == 0) {
                            dialog.pinnedNum = 1;
                        }
                    }

                    JSONObject lastJson = chat.optJSONObject("last_message");
                    if (lastJson != null) {
                        // T78: legacy XOE1 rows parse to null (skipped) — the
                        // dialog then simply has no preview line
                        TLRPC.TL_message last = parseMessage(account, lastJson, dialogId, isGroup,
                                isGroup ? 0 : peer.id, selfId);
                        if (last != null) {
                            dialog.top_message = last.id;
                            dialog.last_message_date = last.date;
                            dialog.read_outbox_max_id = last.id; // v1 has no outbox cursor; sync 'read' events correct it
                            dialog.read_inbox_max_id = dialog.unread_count == 0 ? last.id
                                    : Math.max(0, last.id - dialog.unread_count);
                            container.messages.add(last);
                        }
                    }
                    container.dialogs.add(dialog);
                } catch (JSONException e) {
                    FileLog.e("TlJsonMapper: malformed chat in list", e);
                }
            }
        }
        container.count = container.dialogs.size();
        return container;
    }

    /**
     * {@code /messages/history.php} messages (ascending, oldest first) to
     * TL_message objects in the same order. The dispatcher decides the
     * ordering Telegram expects (descending for getHistory) — the mapper
     * stays a pure JSON->TL translator.
     */
    public static ArrayList<TLRPC.TL_message> parseHistory(int account, JSONArray messagesJson, long dialogId,
                                                           boolean isGroup, long peerUserId,
                                                           long selfId) throws JSONException {
        ArrayList<TLRPC.TL_message> messages = new ArrayList<>();
        if (messagesJson != null) {
            for (int a = 0; a < messagesJson.length(); a++) {
                JSONObject msg = messagesJson.getJSONObject(a);
                // T78: legacy XOE1 rows parse to null and are skipped (the
                // pre-T78 protocol is amputated; the row is dead history)
                TLRPC.TL_message parsed = parseMessage(account, msg, dialogId, isGroup, peerUserId, selfId);
                if (parsed != null) {
                    messages.add(parsed);
                }
            }
        }
        return messages;
    }

    /**
     * T87 — re-opens a row that was poisoned at parse time (the XOSC1/XOSF1
     * decrypt failed then; the envelope was retained in params as xoS1Env
     * with the xoS1Locked marker). Storage reloads never re-run parseMessage,
     * so without this the "🔒" text would be permanent. Stateless ECIES:
     * the retry is deterministic and cheap; a genuinely dead identity simply
     * keeps failing (honest 🔒) instead of corrupting anything.
     *
     * Mirrors parseMessage's inner-application + media post-processing for
     * the "m" envelope shape (keys registered, media rebuilt).
     *
     * @return true when the row was mutated (text and, for media, keys+media)
     */
    public static boolean healXosc1Row(int account, TLRPC.TL_message message) {
        try {
            if (message == null || message.params == null
                    || !"1".equals(message.params.get("xoS1Locked"))) {
                return false;
            }
            String env = message.params.get("xoS1Env");
            if (env == null || !org.telegram.tgnet.rest.e2ee.XoSecretEnvelope.isEnvelope(env)) {
                return false;
            }
            long senderId = message.from_id instanceof TLRPC.TL_peerUser
                    ? ((TLRPC.TL_peerUser) message.from_id).user_id : 0;
            long chatId = message.peer_id instanceof TLRPC.TL_peerChat
                    ? ((TLRPC.TL_peerChat) message.peer_id).chat_id : 0;
            if (senderId == 0) {
                return false;
            }
            long selfId = org.telegram.messenger.UserConfig.getInstance(account).clientUserId;
            final String inner;
            final byte[] openedFileKey;
            if (senderId == selfId) {
                inner = org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                        .getSentInnerForRender(message.id);
                openedFileKey = null;
            } else if (chatId > 0) {
                // secret chats: peer_id = TL_peerChat(chat_id = backend chat id),
                // exactly the value parseMessage passed as -dialogId
                inner = org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                        .decryptFromPeer(chatId, senderId, env);
                openedFileKey = null;
            } else {
                // XOSF1 cloud-file rows address the peer by user dialog id;
                // the file key is ss-derived, not transported in the inner
                org.telegram.tgnet.rest.e2ee.XoSecret.OpenedMedia opened =
                        org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                                .decryptMediaFromPeer(message.dialog_id, senderId, env);
                inner = opened != null ? opened.inner : null;
                openedFileKey = opened != null ? opened.fileKey : null;
            }
            if (inner == null) {
                return false;
            }
            org.json.JSONObject e2eeInner = new org.json.JSONObject(inner);
            String type = e2eeInner.optString("t", "t");
            if ("m".equals(type)) {
                message.message = e2eeInner.isNull("cap") ? "" : e2eeInner.optString("cap", "");
            } else {
                message.message = e2eeInner.optString("x", "");
            }
            // media envelopes: register the keys + rebuild the visible media,
            // byte-for-byte the same contract as parseMessage's post-processing
            if ("m".equals(type) && message.media instanceof TLRPC.TL_messageMediaDocument
                    && ((TLRPC.TL_messageMediaDocument) message.media).document instanceof TLRPC.TL_document) {
                try {
                    TLRPC.TL_document doc = (TLRPC.TL_document) ((TLRPC.TL_messageMediaDocument) message.media).document;
                    org.telegram.tgnet.rest.e2ee.XoSecret.MediaMeta meta = openedFileKey != null
                            ? org.telegram.tgnet.rest.e2ee.XoSecret.parseMediaMeta(e2eeInner, openedFileKey)
                            : org.telegram.tgnet.rest.e2ee.XoSecret.parseMediaMeta(e2eeInner);
                    if (meta != null) {
                        org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account).noteMediaKeys(doc.id, meta);
                        if (meta.thumbFileId > 0 && meta.thumbKey != null) {
                            org.telegram.tgnet.rest.e2ee.XoSecret.MediaMeta tm =
                                    new org.telegram.tgnet.rest.e2ee.XoSecret.MediaMeta();
                            tm.fileKey = meta.thumbKey;
                            tm.chunkSize = meta.chunkSize;
                            tm.thumbEncrypted = true;
                            tm.thumbFileId = meta.thumbFileId;
                            org.telegram.tgnet.rest.e2ee.XoSecret.getInstance(account)
                                    .noteMediaKeys(meta.thumbFileId, tm);
                        }
                        org.json.JSONObject mediaJson = new org.json.JSONObject();
                        mediaJson.put("file_id", doc.id);
                        mediaJson.put("thumb_file_id", meta.thumbFileId);
                        message.media = rebuildE2eeMedia(meta, mediaJson, message.date);
                    }
                } catch (Exception e) {
                    FileLog.e("TlJsonMapper: xosc1 heal media patch failed", e);
                }
            }
            message.params.remove("xoS1Locked");
            org.telegram.tgnet.rest.e2ee.XoE2eeLog.event(account, "secret.row.healed", senderId, "chat=" + chatId);
            return true;
        } catch (Throwable t) {
            FileLog.e("TlJsonMapper: xosc1 heal failed", t);
            return false;
        }
    }

    /**
     * T71: rebuilds the display media for an E2EE file row. The server row
     * is kind='e2ee' + application/octet-stream + no dimensions; the
     * decrypted envelope carries the real mime/name/w/h/duration. The SIZE
     * stays the CIPHERTEXT size from the server row on purpose — the
     * download attestation (X-File-Size / X-Range-Sha256) is over the
     * ciphertext bytes and must not be patched.
     */
    /** T82: public — XoSecret.applyPwUnlock reuses this builder for unlocks. */
    public static TLRPC.MessageMedia rebuildE2eeMedia(org.telegram.tgnet.rest.e2ee.XoSecret.MediaMeta meta,
                                                       JSONObject mediaJson, int messageDate) {
        if (mediaJson == null) {
            return new TLRPC.TL_messageMediaEmpty();
        }
        long size = Math.max(0, mediaJson.optLong("size", 0));
        String mime = meta.mime == null ? "application/octet-stream" : meta.mime;
        if (mime.startsWith("image/") && meta.width > 0 && meta.height > 0
                && !"image/gif".equals(mime)) {
            long fileId = mediaJson.optLong("file_id", 0);
            long thumbFileId = mediaJson.optLong("thumb_file_id", 0);
            return photoMedia(fileId, size, meta.width, meta.height, thumbFileId, messageDate);
        }
        return rebuildE2eeDocument(meta, mediaJson, messageDate);
    }

    /**
     * T82: ALWAYS a document (no image special-case). XOSF2 rows keep the
     * document shape across the unlock transition so the in-place
     * MessageObject mutation never flips the row's type mid-render.
     */
    public static TLRPC.MessageMedia rebuildE2eeDocument(org.telegram.tgnet.rest.e2ee.XoSecret.MediaMeta meta,
                                                         JSONObject mediaJson, int messageDate) {
        if (mediaJson == null) {
            return new TLRPC.TL_messageMediaEmpty();
        }
        long fileId = mediaJson.optLong("file_id", 0);
        long size = Math.max(0, mediaJson.optLong("size", 0));
        long thumbFileId = mediaJson.optLong("thumb_file_id", 0);
        String mime = meta.mime == null ? "application/octet-stream" : meta.mime;
        // NOTE: no image special-case here — this builder ALWAYS returns a
        // document (the rebuildE2eeMedia wrapper owns the photo branch).
        TLRPC.MessageMedia media = documentMedia(fileId, mime, size, meta.name, "e2ee",
                meta.width, meta.height, meta.duration, thumbFileId, messageDate);
        // T75: the animated attribute rides the envelope's EXPLICIT flag.
        // T76: the legacy ".mp4 name" heuristic is restricted to envelopes
        // that predate the "an" field entirely (animatedKnown == false) —
        // with the field present it is authoritative. The old fallback fired
        // on EVERY .mp4-named real video (nearly all of them), which is the
        // "GIF type is broken" field report in its reverse form.
        TLRPC.TL_document document = media.document instanceof TLRPC.TL_document
                ? (TLRPC.TL_document) media.document : null;
        if (document != null) {
            boolean legacyAnimated = !meta.animatedKnown && !meta.animated && mime.startsWith("video/")
                    && meta.name != null && meta.name.endsWith(".mp4");
            if (meta.animated || legacyAnimated) {
                document.attributes.add(new TLRPC.TL_documentAttributeAnimated());
                document.access_hash = GIF_ACCESS_HASH_SENTINEL;
            }
        }
        return media;
    }
}
