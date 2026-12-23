package today.honkai.oronix.store;

import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.ui.UiKit;

/**
 * ViewHolder-backed {@link BaseAdapter} for {@link StoreActivity}'s Browse, Installed, and Whitelist tabs.
 */
final class StoreListAdapter extends BaseAdapter {
    static final int TAB_BROWSE = 0;
    static final int TAB_INSTALLED = 1;
    static final int TAB_WHITELIST = 2;

    interface Callbacks {
        void onBrowseClick(NixStoreLogic.PkgRow row);
        void onInstalledClick(NixStoreLogic.InstalledPkg pkg);
        void onInstalledRemove(NixStoreLogic.InstalledPkg pkg);
        void onWhitelistRemove(String attr);
    }

    private final StoreActivity act;
    private final UiKit.Palette p;
    private final Callbacks cb;

    private int activeTab = TAB_BROWSE;
    private List<NixStoreLogic.PkgRow> browseRows = Collections.emptyList();
    private List<NixStoreLogic.InstalledPkg> installedRows = Collections.emptyList();
    private List<String> whitelistRows = Collections.emptyList();
    private Map<String, NixStoreLogic.InstalledPkg> installedByAttr = Collections.emptyMap();
    private Map<String, NixStoreRepo.UpdateInfo> installedUpdates = Collections.emptyMap();
    private Set<String> whitelist = Collections.emptySet();

    StoreListAdapter(StoreActivity act, UiKit.Palette p, Callbacks cb) {
        this.act = act;
        this.p = p;
        this.cb = cb;
    }

    void updateData(int activeTab,
                    List<NixStoreLogic.PkgRow> browseRows,
                    List<NixStoreLogic.InstalledPkg> installedRows,
                    List<String> whitelistRows,
                    Map<String, NixStoreLogic.InstalledPkg> installedByAttr,
                    Map<String, NixStoreRepo.UpdateInfo> installedUpdates,
                    Set<String> whitelist) {
        this.activeTab = activeTab;
        this.browseRows = browseRows;
        this.installedRows = installedRows;
        this.whitelistRows = whitelistRows;
        this.installedByAttr = installedByAttr;
        this.installedUpdates = installedUpdates;
        this.whitelist = whitelist;
        notifyDataSetChanged();
    }

    @Override public int getViewTypeCount() { return 3; }

    @Override public int getItemViewType(int pos) { return activeTab; }

    @Override public int getCount() {
        if (activeTab == TAB_BROWSE) return browseRows.size();
        if (activeTab == TAB_INSTALLED) return installedRows.size();
        return whitelistRows.size();
    }

    @Override public Object getItem(int pos) {
        if (activeTab == TAB_BROWSE) return browseRows.get(pos);
        if (activeTab == TAB_INSTALLED) return installedRows.get(pos);
        return whitelistRows.get(pos);
    }

    @Override public long getItemId(int pos) { return pos; }

    @Override public View getView(int pos, View convertView, ViewGroup parent) {
        if (activeTab == TAB_BROWSE) return bindBrowse(browseRows.get(pos), convertView);
        if (activeTab == TAB_INSTALLED) return bindInstalled(installedRows.get(pos), convertView);
        return bindWhitelist(whitelistRows.get(pos), convertView);
    }

    private View bindBrowse(NixStoreLogic.PkgRow row, View convertView) {
        BrowseHolder h;
        if (convertView != null && convertView.getTag() instanceof BrowseHolder) {
            h = (BrowseHolder) convertView.getTag();
        } else {
            h = new BrowseHolder();
            convertView = h.wrap;
            convertView.setTag(h);
        }
        h.nameTv.setText(row.attr);
        boolean hasVer = !row.version.isEmpty();
        h.versionTv.setText(hasVer ? row.version : "");
        h.versionTv.setVisibility(hasVer ? View.VISIBLE : View.GONE);
        h.unfreePill.setVisibility(row.unfree ? View.VISIBLE : View.GONE);
        h.fhsPill.setVisibility(!NixStoreLogic.fhsBaseAttr(row.attr).isEmpty() ? View.VISIBLE : View.GONE);
        h.whitelistPill.setVisibility(whitelist.contains(row.attr) ? View.VISIBLE : View.GONE);
        h.installedPill.setVisibility(installedByAttr.containsKey(row.attr) ? View.VISIBLE : View.GONE);
        boolean hasDesc = !row.description.isEmpty();
        h.descTv.setText(hasDesc ? row.description : "");
        h.descTv.setVisibility(hasDesc ? View.VISIBLE : View.GONE);
        h.card.setOnClickListener(v -> cb.onBrowseClick(row));
        return convertView;
    }

    private View bindInstalled(NixStoreLogic.InstalledPkg pkg, View convertView) {
        InstalledHolder h;
        if (convertView != null && convertView.getTag() instanceof InstalledHolder) {
            h = (InstalledHolder) convertView.getTag();
        } else {
            h = new InstalledHolder();
            convertView = h.wrap;
            convertView.setTag(h);
        }
        h.nameTv.setText(pkg.displayTitle());
        boolean managed = pkg.isManaged();
        h.revPillTv.setText(managed ? NixStoreLogic.shortRev(pkg.rev) : I18n.t(S.store_badge_external));
        h.revPillTv.setTextColor(managed ? p.greenPillText : p.textSecondary);
        h.revPill.setBackground(managed ? h.greenPillBg : h.mutedPillBg);

        NixStoreRepo.UpdateInfo upd = installedUpdates.get(pkg.profileKey);
        if (upd != null) {
            if (!upd.sameVersion && !upd.row.version.isEmpty()) {
                String v = upd.row.version.length() > 12 ? (upd.row.version.substring(0, 11) + "…") : upd.row.version;
                h.updatePillTv.setText(I18n.t(upd.isForward ? S.store_badge_update_arrow : S.store_badge_switch_arrow, v));
                h.updatePillTv.setTextColor(p.accentText);
                h.updatePill.setBackground(h.accentPillBg);
            } else {
                h.updatePillTv.setText(I18n.t(S.store_badge_source_changed));
                h.updatePillTv.setTextColor(p.textSecondary);
                h.updatePill.setBackground(h.updateMutedBg);
            }
            h.updatePill.setVisibility(View.VISIBLE);
        } else {
            h.updatePill.setVisibility(View.GONE);
        }

        String sub = NixStoreLogic.storePathDisplayName(pkg.storePath);
        if (managed && !NixStoreLogic.DEFAULT_SOURCE_ID.equals(pkg.sourceId)) sub += " · " + pkg.sourceId;
        if (!pkg.desktopKeys.isEmpty()) {
            int dn = pkg.desktopKeys.size();
            sub += I18n.p(S.store_app_count_one, S.store_app_count_other, dn, dn);
        }
        h.subTv.setText(sub);
        h.removeBtn.setOnClickListener(v -> cb.onInstalledRemove(pkg));
        h.card.setOnClickListener(v -> cb.onInstalledClick(pkg));
        return convertView;
    }

    private View bindWhitelist(String attr, View convertView) {
        WhitelistHolder h;
        if (convertView != null && convertView.getTag() instanceof WhitelistHolder) {
            h = (WhitelistHolder) convertView.getTag();
        } else {
            h = new WhitelistHolder();
            convertView = h.wrap;
            convertView.setTag(h);
        }
        h.attrTv.setText(attr);
        h.removeBtn.setOnClickListener(v -> cb.onWhitelistRemove(attr));
        return convertView;
    }

    private LinearLayout cardWrapper() {
        LinearLayout wrap = new LinearLayout(act);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(0, dp(3), 0, dp(3));
        return wrap;
    }

    private LinearLayout cardBody() {
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(UiKit.rippleRound(act, p.surface, p.surfacePressed, 14f));
        card.setPadding(dp(14), dp(11), dp(12), dp(11));
        return card;
    }

    private TextView dangerChip(String label) {
        TextView rm = UiKit.text(act, label, 12.5f, p.danger, UiKit.SANS_MED);
        rm.setBackground(UiKit.rippleRound(act, p.dangerSoft, p.surfacePressed, 999f));
        rm.setPadding(dp(12), dp(6), dp(12), dp(6));
        rm.setClickable(true);
        return rm;
    }

    private int dp(float v) { return UiKit.dp(act, v); }

    private final class BrowseHolder {
        final LinearLayout wrap = cardWrapper();
        final LinearLayout card = cardBody();
        final TextView nameTv;
        final TextView versionTv;
        final LinearLayout unfreePill;
        final LinearLayout fhsPill;
        final LinearLayout whitelistPill;
        final LinearLayout installedPill;
        final TextView descTv;

        BrowseHolder() {
            LinearLayout col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);

            LinearLayout top = new LinearLayout(act);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            nameTv = UiKit.text(act, "", 14.5f, p.textPrimary, UiKit.SANS_MED);
            UiKit.ellipsizeSingle(nameTv);
            top.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            versionTv = UiKit.text(act, "", 11.5f, p.textTertiary, UiKit.SANS);
            UiKit.ellipsizeSingle(versionTv);
            versionTv.setMaxWidth(dp(96));
            top.addView(versionTv, UiKit.lpWrap(act, 6, 0, 0, 0));

            unfreePill = UiKit.pill(act, "unfree", p.dangerSoft, p.danger, 0, 18, 10f, 999f);
            top.addView(unfreePill, UiKit.lpWrap(act, 6, 0, 0, 0));

            fhsPill = UiKit.pill(act, "FHS", p.dangerSoft, p.danger, 0, 18, 10f, 999f);
            top.addView(fhsPill, UiKit.lpWrap(act, 6, 0, 0, 0));

            whitelistPill = UiKit.pill(act, I18n.t(S.store_tab_whitelist), p.accentSoft, p.accentText, 0, 18, 10f, 999f);
            top.addView(whitelistPill, UiKit.lpWrap(act, 6, 0, 0, 0));

            installedPill = UiKit.pill(act, I18n.t(S.store_badge_installed), p.greenPill, p.greenPillText, 0, 18, 10f, 999f);
            top.addView(installedPill, UiKit.lpWrap(act, 6, 0, 0, 0));
            col.addView(top);

            descTv = UiKit.text(act, "", 12.5f, p.textSecondary, UiKit.SANS);
            descTv.setMaxLines(2);
            descTv.setEllipsize(TextUtils.TruncateAt.END);
            descTv.setPadding(0, dp(3), 0, 0);
            col.addView(descTv);

            card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            wrap.addView(card, UiKit.lpMatchWrap(act, 0, 0));
        }
    }

    private final class InstalledHolder {
        final LinearLayout wrap = cardWrapper();
        final LinearLayout card = cardBody();
        final TextView nameTv;
        final LinearLayout revPill;
        final TextView revPillTv;
        final LinearLayout updatePill;
        final TextView updatePillTv;
        final TextView subTv;
        final TextView removeBtn;
        final Drawable greenPillBg = UiKit.roundRect(act, p.greenPill, 999f);
        final Drawable mutedPillBg = UiKit.roundRect(act, p.surfaceMuted, 999f);
        final Drawable accentPillBg = UiKit.roundRect(act, p.accentSoft, 999f);
        final Drawable updateMutedBg = UiKit.roundRect(act, p.surfaceMuted, 999f);

        InstalledHolder() {
            LinearLayout col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);

            LinearLayout top = new LinearLayout(act);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            nameTv = UiKit.text(act, "", 14.5f, p.textPrimary, UiKit.SANS_MED);
            UiKit.ellipsizeSingle(nameTv);
            top.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            revPill = UiKit.pill(act, "", p.greenPill, p.greenPillText, 0, 18, 10f, 999f);
            revPillTv = (TextView) revPill.getChildAt(0);
            top.addView(revPill, UiKit.lpWrap(act, 6, 0, 0, 0));

            updatePill = UiKit.pill(act, "", p.accentSoft, p.accentText, 0, 18, 10f, 999f);
            updatePillTv = (TextView) updatePill.getChildAt(0);
            top.addView(updatePill, UiKit.lpWrap(act, 4, 0, 0, 0));
            col.addView(top);

            subTv = UiKit.text(act, "", 12f, p.textSecondary, UiKit.SANS);
            UiKit.ellipsizeSingle(subTv);
            subTv.setPadding(0, dp(3), 0, 0);
            col.addView(subTv);

            card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            removeBtn = dangerChip(I18n.t(S.common_uninstall));
            card.addView(removeBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
            wrap.addView(card, UiKit.lpMatchWrap(act, 0, 0));
        }
    }

    private final class WhitelistHolder {
        final LinearLayout wrap = cardWrapper();
        final LinearLayout card = cardBody();
        final TextView attrTv;
        final TextView removeBtn;

        WhitelistHolder() {
            attrTv = UiKit.text(act, "", 14.5f, p.textPrimary, Typeface.MONOSPACE);
            UiKit.ellipsizeSingle(attrTv);
            card.addView(attrTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            removeBtn = dangerChip(I18n.t(S.common_remove));
            card.addView(removeBtn, UiKit.lpWrap(act, 8, 0, 0, 0));
            wrap.addView(card, UiKit.lpMatchWrap(act, 0, 0));
        }
    }
}
