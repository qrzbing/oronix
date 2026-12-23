/*
 * Host unit test for Oronix's Wayland xdg-dialog-v1 (stable v1) protocol:
 * global advertisement/binding, 3-state effective modal classification,
 * duplicate get_xdg_dialog already_used error, immediate set_modal/unset_modal,
 * manager destroy lifetime, dialog destroy reset, and inert anti-aliasing
 * across g_wins[] slot reuse after destroy_win.
 */
#include "wl_test_harness.h"
#include <assert.h>

/* --- Mock JNI callbacks capturing CB_OPEN / CB_CLOSE / CB_PARENT / CB_MODAL --- */
#define MOCK_MID_MODAL ((jmethodID)18)

struct cb_rec {
    enum cb_kind kind;
    int win_id;
    int arg0;
};

static struct cb_rec g_cb_log[64];
static int g_ncb_log = 0;
static int g_modal_mid_lookups = 0;

static jmethodID mock_get_static_mid(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    (void)env; (void)cls;
    if (strcmp(name, "onWindowModal") == 0 && strcmp(sig, "(II)V") == 0) {
        g_modal_mid_lookups++;
        return MOCK_MID_MODAL;
    }
    return NULL;
}

static void mock_call_static_void(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)env; (void)cls;
    if (mid == g_mid_open) {
        int wid = va_arg(ap, int);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jstring);
        assert(g_ncb_log < 64);
        g_cb_log[g_ncb_log++] = (struct cb_rec){ CB_OPEN, wid, 0 };
    } else if (mid == g_mid_close) {
        int wid = va_arg(ap, int);
        assert(g_ncb_log < 64);
        g_cb_log[g_ncb_log++] = (struct cb_rec){ CB_CLOSE, wid, 0 };
    } else if (mid == g_mid_parent) {
        int wid = va_arg(ap, int);
        int pid = va_arg(ap, int);
        assert(g_ncb_log < 64);
        g_cb_log[g_ncb_log++] = (struct cb_rec){ CB_PARENT, wid, pid };
    } else if (mid == MOCK_MID_MODAL) {
        int wid = va_arg(ap, int);
        int mode = va_arg(ap, int);
        assert(g_ncb_log < 64);
        g_cb_log[g_ncb_log++] = (struct cb_rec){ CB_MODAL, wid, mode };
    }
}

static void clear_cbs(void) { g_ncb_log = 0; }

static int find_delete_id(uint32_t deleted_id) {
    for (int i = 0; i < g_wl_nevs; i++) {
        if (g_wl_evs[i].obj == 1 && g_wl_evs[i].op == 1 && g_wl_evs[i].args[0] == deleted_id) return i;
    }
    return -1;
}

static struct wl_win *create_toplevel(int cidx, uint32_t comp_id, uint32_t xdg_id,
                                      uint32_t surf_id, uint32_t xsurf_id, uint32_t tl_id) {
    wl_test_send_u32_1(cidx, comp_id, 0, surf_id);          /* wl_compositor.create_surface */
    wl_test_send_u32_2(cidx, xdg_id, 2, xsurf_id, surf_id); /* xdg_wm_base.get_xdg_surface */
    wl_test_send_u32_1(cidx, xsurf_id, 1, tl_id);           /* xdg_surface.get_toplevel */
    struct wl_surf *s = surf_get(&g_clients[cidx], surf_id);
    assert(s && s->win_idx >= 0);
    return &g_wins[s->win_idx];
}

int main(void) {
    wl_test_gpu_reset();
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){
        .get_static_mid = mock_get_static_mid,
        .call_static_void = mock_call_static_void,
    });
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_parent = (jmethodID)15;
    g_disp_w = 1920; g_disp_h = 1080; g_disp_scale120 = 240;

    /* 1. Verify registry advertises xdg_wm_dialog_v1 (v1) as G_XDG_DIALOG (18),
     *    and a legacy client that never binds it maps with CB_MODAL(..., WL_MODAL_LEGACY_UNKNOWN = 0). */
    int peer0 = -1;
    int c0 = wl_test_setup_client(0, &peer0);
    wl_test_send_u32_1(c0, 1, 1, 2); /* wl_display.get_registry(2) */
    wl_test_drain_client_out(c0, peer0);
    int saw_dialog = 0;
    for (int i = 0; i < g_wl_nevs; i++) {
        if (g_wl_evs[i].obj == 2 && g_wl_evs[i].op == 0) {
            uint32_t gid = g_wl_evs[i].args[0];
            uint32_t slen = g_wl_evs[i].args[1];
            const char *name = (const char *)(g_wl_evs[i].raw + 8);
            uint32_t ver = 0;
            memcpy(&ver, g_wl_evs[i].raw + 8 + align4(slen), 4);
            if (gid == G_XDG_DIALOG && gid == 18U &&
                strcmp(name, "xdg_wm_dialog_v1") == 0 && ver == 1U) {
                saw_dialog = 1;
            }
        }
    }
    assert(saw_dialog == 1);

    wl_test_send_bind(c0, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(c0, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    assert(g_clients[c0].has_xdg_dialog_mgr == 0);

    clear_cbs();
    struct wl_win *w_leg1 = create_toplevel(c0, 3, 4, 10, 11, 12);
    int wid_leg1 = w_leg1->win_id;
    wl_test_send_req(c0, 10, 6, NULL); /* wl_surface.commit -> initial map */
    assert(g_ncb_log == 2);
    assert(g_cb_log[0].kind == CB_OPEN && g_cb_log[0].win_id == wid_leg1);
    assert(g_cb_log[1].kind == CB_MODAL && g_cb_log[1].win_id == wid_leg1 &&
           g_cb_log[1].arg0 == WL_MODAL_LEGACY_UNKNOWN);

    /* Legacy child with set_parent before commit: CB_OPEN -> CB_PARENT -> CB_MODAL(0) */
    clear_cbs();
    struct wl_win *w_leg2 = create_toplevel(c0, 3, 4, 13, 14, 15);
    int wid_leg2 = w_leg2->win_id;
    wl_test_send_u32_1(c0, 15, 1, 12); /* xdg_toplevel.set_parent(12) */
    wl_test_send_req(c0, 13, 6, NULL); /* wl_surface.commit */
    assert(g_ncb_log == 3);
    assert(g_cb_log[0].kind == CB_OPEN && g_cb_log[0].win_id == wid_leg2);
    assert(g_cb_log[1].kind == CB_PARENT && g_cb_log[1].win_id == wid_leg2 && g_cb_log[1].arg0 == wid_leg1);
    assert(g_cb_log[2].kind == CB_MODAL && g_cb_log[2].win_id == wid_leg2 &&
           g_cb_log[2].arg0 == WL_MODAL_LEGACY_UNKNOWN);
    wl_test_teardown_client(c0, peer0);

    /* 2. Client that binds xdg_wm_dialog_v1 without calling get_xdg_dialog maps with MODAL_EXPLICIT_FALSE (1),
     *    and xdg_dialog_v1 lifecycle (default=1, set_modal=2, unset_modal=1, manager destroy, dialog destroy=1). */
    int peer1 = -1;
    int c1 = wl_test_setup_client(1, &peer1);
    wl_test_send_u32_1(c1, 1, 1, 2);
    wl_test_send_bind(c1, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(c1, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    wl_test_send_bind(c1, 2, G_XDG_DIALOG, "xdg_wm_dialog_v1", 1, 5);
    assert(g_clients[c1].has_xdg_dialog_mgr == 1);
    wl_test_drain_client_out(c1, peer1);
    wl_test_clear_evs();

    /* 2a. Window without get_xdg_dialog maps with WL_MODAL_EXPLICIT_FALSE (1) */
    clear_cbs();
    struct wl_win *w_plain = create_toplevel(c1, 3, 4, 10, 11, 12);
    int wid_plain = w_plain->win_id;
    wl_test_send_req(c1, 10, 6, NULL);
    assert(g_ncb_log == 2);
    assert(g_cb_log[0].kind == CB_OPEN && g_cb_log[0].win_id == wid_plain);
    assert(g_cb_log[1].kind == CB_MODAL && g_cb_log[1].win_id == wid_plain &&
           g_cb_log[1].arg0 == WL_MODAL_EXPLICIT_FALSE);

    /* 2b. Window with get_xdg_dialog before commit: default state is EXPLICIT_FALSE (1), aux stores win_id */
    clear_cbs();
    struct wl_win *w_dlg = create_toplevel(c1, 3, 4, 20, 21, 22);
    int wid_dlg = w_dlg->win_id;
    wl_test_send_u32_2(c1, 5, 1, 30, 22); /* xdg_wm_dialog_v1.get_xdg_dialog(30, 22) */
    struct wl_obj *dlg_obj = obj_get(&g_clients[c1], 30);
    assert(dlg_obj && dlg_obj->type == OBJ_XDG_DIALOG);
    assert(dlg_obj->ptr == NULL);
    assert(dlg_obj->aux == (uint32_t)wid_dlg);
    assert(w_dlg->dialog_id == 30U && w_dlg->dialog_modal == 0);
    assert(g_ncb_log == 0); /* unmapped: no CB_MODAL yet */

    wl_test_send_req(c1, 20, 6, NULL); /* initial map */
    assert(g_ncb_log == 2);
    assert(g_cb_log[0].kind == CB_OPEN && g_cb_log[0].win_id == wid_dlg);
    assert(g_cb_log[1].kind == CB_MODAL && g_cb_log[1].win_id == wid_dlg &&
           g_cb_log[1].arg0 == WL_MODAL_EXPLICIT_FALSE);

    /* Immediate set_modal (op 1) without commit -> CB_MODAL(..., 2) */
    clear_cbs();
    wl_test_send_req(c1, 30, 1, NULL);
    assert(w_dlg->dialog_modal == 1);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == wid_dlg && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_TRUE);

    /* Immediate unset_modal (op 2) without commit -> CB_MODAL(..., 1) */
    clear_cbs();
    wl_test_send_req(c1, 30, 2, NULL);
    assert(w_dlg->dialog_modal == 0);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == wid_dlg && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_FALSE);

    /* Destroy xdg_wm_dialog_v1 manager (op 0): existing xdg_dialog_v1 (30) stays valid */
    wl_test_clear_evs(); clear_cbs();
    wl_test_send_req(c1, 5, 0, NULL);
    wl_test_drain_client_out(c1, peer1);
    assert(find_delete_id(5) >= 0);
    assert(g_clients[c1].has_xdg_dialog_mgr == 1);

    wl_test_send_req(c1, 30, 1, NULL); /* set_modal still works after manager destroy */
    assert(w_dlg->dialog_modal == 1);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == wid_dlg && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_TRUE);

    /* Destroy xdg_dialog_v1 (op 0): resets dialog_id/dialog_modal and emits CB_MODAL(..., 1) */
    wl_test_clear_evs(); clear_cbs();
    wl_test_send_req(c1, 30, 0, NULL);
    wl_test_drain_client_out(c1, peer1);
    assert(find_delete_id(30) >= 0);
    assert(w_dlg->dialog_id == 0U && w_dlg->dialog_modal == 0);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == wid_dlg && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_FALSE);

    /* Re-bind manager and verify pre-map set_modal maps directly as WL_MODAL_EXPLICIT_TRUE (2) */
    wl_test_send_bind(c1, 2, G_XDG_DIALOG, "xdg_wm_dialog_v1", 1, 6);
    clear_cbs();
    struct wl_win *w_pre = create_toplevel(c1, 3, 4, 23, 24, 25);
    int wid_pre = w_pre->win_id;
    wl_test_send_u32_2(c1, 6, 1, 31, 25); /* get_xdg_dialog(31, 25) */
    wl_test_send_req(c1, 31, 1, NULL);    /* set_modal before commit */
    assert(g_ncb_log == 0);               /* not mapped yet */
    wl_test_send_req(c1, 23, 6, NULL);    /* initial commit -> maps directly with modal=2 */
    assert(g_ncb_log == 2);
    assert(g_cb_log[0].kind == CB_OPEN && g_cb_log[0].win_id == wid_pre);
    assert(g_cb_log[1].kind == CB_MODAL && g_cb_log[1].win_id == wid_pre &&
           g_cb_log[1].arg0 == WL_MODAL_EXPLICIT_TRUE);

    /* Re-attaching a new dialog on w_dlg after destroying dialog 30 succeeds */
    clear_cbs();
    wl_test_send_u32_2(c1, 6, 1, 32, 22);
    assert(w_dlg->dialog_id == 32U && w_dlg->dialog_modal == 0);
    wl_test_send_req(c1, 32, 1, NULL);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == wid_dlg && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_TRUE);
    wl_test_teardown_client(c1, peer1);

    /* 3. Duplicate get_xdg_dialog on the same toplevel emits protocol error already_used (code 0) */
    int peer2 = -1;
    int c2 = wl_test_setup_client(2, &peer2);
    wl_test_send_u32_1(c2, 1, 1, 2);
    wl_test_send_bind(c2, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(c2, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    wl_test_send_bind(c2, 2, G_XDG_DIALOG, "xdg_wm_dialog_v1", 1, 5);
    (void)create_toplevel(c2, 3, 4, 10, 11, 12);
    wl_test_send_u32_2(c2, 5, 1, 30, 12); /* first dialog -> ok */
    assert(g_clients[c2].dead == 0);
    wl_test_drain_client_out(c2, peer2);
    wl_test_clear_evs();

    wl_test_send_u32_2(c2, 5, 1, 31, 12); /* duplicate dialog -> already_used (0) */
    wl_test_drain_client_out(c2, peer2);
    int ei = wl_test_find_ev(1, 0, 0); /* wl_display.error */
    assert(ei >= 0);
    assert(g_wl_evs[ei].args[0] == 5U); /* object id = xdg_wm_dialog_v1 */
    assert(g_wl_evs[ei].args[1] == 0U); /* error code 0 = already_used */
    assert(strcmp((const char *)(g_wl_evs[ei].raw + 12), "already_used") == 0);
    assert(g_clients[c2].dead == 1);
    wl_test_teardown_client(c2, peer2);

    /* 4. Inert behavior after destroy_win + exact g_wins[] slot reuse anti-aliasing test */
    int peer3 = -1;
    int c3 = wl_test_setup_client(3, &peer3);
    wl_test_send_u32_1(c3, 1, 1, 2);
    wl_test_send_bind(c3, 2, G_COMPOSITOR, "wl_compositor", 6, 3);
    wl_test_send_bind(c3, 2, G_XDG_BASE,   "xdg_wm_base", 3, 4);
    wl_test_send_bind(c3, 2, G_XDG_DIALOG, "xdg_wm_dialog_v1", 1, 5);

    struct wl_win *w_old = create_toplevel(c3, 3, 4, 10, 11, 12);
    int old_slot_idx = (int)(w_old - g_wins);
    int old_wid = w_old->win_id;
    wl_test_send_u32_2(c3, 5, 1, 50, 12); /* dialog 50 -> w_old */
    wl_test_send_req(c3, 50, 1, NULL);    /* set_modal */
    wl_test_send_req(c3, 10, 6, NULL);    /* map w_old */
    assert(w_old->dialog_id == 50U && w_old->dialog_modal == 1);

    /* Destroy toplevel/surface while keeping dialog 50 alive */
    clear_cbs();
    wl_test_send_req(c3, 12, 0, NULL); /* xdg_toplevel.destroy -> destroy_win */
    wl_test_send_req(c3, 11, 0, NULL); /* xdg_surface.destroy */
    wl_test_send_req(c3, 10, 0, NULL); /* wl_surface.destroy */
    assert(g_wins[old_slot_idx].in_use == 0);
    assert(g_wins[old_slot_idx].dialog_id == 0U);
    assert(g_wins[old_slot_idx].dialog_modal == 0);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_CLOSE && g_cb_log[0].win_id == old_wid);

    /* Allocate a new window and verify it reuses the EXACT same g_wins[] slot with a fresh win_id */
    clear_cbs();
    struct wl_win *w_new = create_toplevel(c3, 3, 4, 20, 21, 22);
    assert((int)(w_new - g_wins) == old_slot_idx);
    assert(w_new->win_id > old_wid);
    int new_wid = w_new->win_id;
    wl_test_send_req(c3, 20, 6, NULL); /* map w_new -> non-modal (1) */
    assert(g_ncb_log == 2 && g_cb_log[1].kind == CB_MODAL &&
           g_cb_log[1].win_id == new_wid && g_cb_log[1].arg0 == WL_MODAL_EXPLICIT_FALSE);

    /* Requests on stale/inert dialog 50 MUST NOT crash, emit CB_MODAL, or alias w_new */
    clear_cbs(); wl_test_clear_evs();
    wl_test_send_req(c3, 50, 1, NULL); /* inert set_modal */
    wl_test_send_req(c3, 50, 2, NULL); /* inert unset_modal */
    wl_test_send_req(c3, 50, 1, NULL); /* inert set_modal */
    assert(g_ncb_log == 0);
    assert(w_new->dialog_id == 0U && w_new->dialog_modal == 0);

    /* Attach a real dialog 51 to w_new and set modal, then destroy inert dialog 50 */
    wl_test_send_u32_2(c3, 5, 1, 51, 22);
    wl_test_send_req(c3, 51, 1, NULL);
    assert(w_new->dialog_id == 51U && w_new->dialog_modal == 1);
    wl_test_drain_client_out(c3, peer3);
    clear_cbs(); wl_test_clear_evs();

    wl_test_send_req(c3, 50, 0, NULL); /* destroy inert dialog 50 */
    wl_test_drain_client_out(c3, peer3);
    assert(find_delete_id(50) >= 0);
    assert(g_ncb_log == 0); /* must NOT reset or emit CB_MODAL for w_new */
    assert(w_new->dialog_id == 51U && w_new->dialog_modal == 1);
    assert(obj_get(&g_clients[c3], 50) == NULL);

    /* Destroy live dialog 51 cleanly */
    clear_cbs(); wl_test_clear_evs();
    wl_test_send_req(c3, 51, 0, NULL);
    wl_test_drain_client_out(c3, peer3);
    assert(find_delete_id(51) >= 0);
    assert(w_new->dialog_id == 0U && w_new->dialog_modal == 0);
    assert(g_ncb_log == 1 && g_cb_log[0].kind == CB_MODAL &&
           g_cb_log[0].win_id == new_wid && g_cb_log[0].arg0 == WL_MODAL_EXPLICIT_FALSE);
    wl_test_teardown_client(c3, peer3);

    /* Verify drain_cbs resolved WaylandServer.onWindowModal(II)V once and cached it */
    assert(g_modal_mid_lookups == 1);

    printf("ALL wl_xdg_dialog tests passed!\n");
    return 0;
}
