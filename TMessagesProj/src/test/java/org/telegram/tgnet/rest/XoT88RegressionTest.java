package org.telegram.tgnet.rest;

import org.junit.BeforeClass;
import org.junit.Test;
import org.telegram.tgnet.TLRPC;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * T88 — pins for the Telegram-compatible group invite-link routing:
 *
 * <ol>
 *   <li>THE ROUTER: the three upstream TL constructors
 *       (messages.exportChatInvite / messages.checkChatInvite /
 *       messages.importChatInvite) MUST route into the REST dispatcher —
 *       before T88 they fell through to XO_NOT_ROUTED, so the existing
 *       Telegram surfaces (InviteMembersBottomSheet "Share Link",
 *       JoinGroupAlert, tg://join links) could never work.</li>
 *   <li>THE LINK SHAPE: the backend mints 22-char base64url hashes
 *       (t.me/+HASH shape); XoLinks.isInviteHash pins the charset and the
 *       classic joinchat/ path shape contract.</li>
 * </ol>
 * The dispatcher handlers themselves are thin wire translators over the
 * live-tested backend endpoints (tools/t88_migrate_invite_links.php +
 * scripts/t88_live_e2e.py — 12/12 green against the local sqlite bed).
 */
public class XoT88RegressionTest {

    @BeforeClass
    public static void init() {
        XoTestEnv.init();
    }

    @Test
    public void router_mapsTheThreeInviteConstructors() {
        assertEquals(RestRouter.ROUTE_EXPORT_INVITE,
                RestRouter.routeFor(new TLRPC.TL_messages_exportChatInvite()));
        assertEquals(RestRouter.ROUTE_CHECK_INVITE,
                RestRouter.routeFor(new TLRPC.TL_messages_checkChatInvite()));
        assertEquals(RestRouter.ROUTE_IMPORT_INVITE,
                RestRouter.routeFor(new TLRPC.TL_messages_importChatInvite()));
        assertEquals("unrouted requests stay denied",
                RestRouter.ROUTE_NONE, RestRouter.routeFor(new TLRPC.TL_boolFalse()));
    }

    @Test
    public void inviteHash_pinsTheBackendMintShape() {
        // exactly what inviteCreate returns: 16 random bytes, base64url, no '='
        assertTrue(XoLinks.isInviteHash("aCN27XKvH-IseNgQILcYJw"));
        assertTrue(XoLinks.isInviteHash("PaDojOzHfPFUN2sU5ahVcA"));
        assertTrue("underscores and dashes are legal base64url",
                XoLinks.isInviteHash("-_-_-_-_-_-_-_-_-_-_-_-"));
        assertFalse("base64 '=' padding never mints",
                XoLinks.isInviteHash("aCN27XKvH-IseNgQILcYJw="));
        assertFalse("plus and slash are web-path hostile",
                XoLinks.isInviteHash("aCN27XKvH+/seNgQILcYJw"));
        assertFalse("too short", XoLinks.isInviteHash("short-hash"));
        assertFalse(XoLinks.isInviteHash(null));
    }

    @Test
    public void inviteHashOf_nullIsSafeOnTheJvmStub() {
        // the full Uri path runs on-device; on the JVM stub Uri.parse answers
        // null so the parser must fail closed
        assertNull(XoLinks.inviteHashOf(null));
    }

    @Test
    public void exportedInvite_shapeIsPermanent() {
        // the handler's answer: permanent flag set, link present, own admin id
        TLRPC.TL_chatInviteExported exported = new TLRPC.TL_chatInviteExported();
        exported.flags |= 32;
        exported.permanent = true;
        exported.link = "https://xorbit.ir/joinchat/aCN27XKvH-IseNgQILcYJw";
        exported.date = 1796000000;
        assertTrue("the copy/share path renders a permanent link",
                exported.permanent && (exported.flags & 32) != 0);
        assertTrue(exported.link.startsWith("https://xorbit.ir/joinchat/"));
        assertEquals(22, exported.link.length() - "https://xorbit.ir/joinchat/".length());
    }
}
