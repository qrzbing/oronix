package today.honkai.oronix.store;

import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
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
 * ViewHolder-backed {@link BaseAdapter} for {@link StoreActivity}'s Browse (full TSV search,
 * curated featured catalog, and compact direct-attr/download action cards), Installed, and Whitelist tabs.
 */
final class StoreListAdapter extends BaseAdapter {
    static final int TAB_BROWSE = 0;
    static final int TAB_INSTALLED = 1;
    static final int TAB_WHITELIST = 2;

    private static final int TYPE_BROWSE = 0;
    private static final int TYPE_INSTALLED = 1;
    private static final int TYPE_WHITELIST = 2;
    private static final int TYPE_FEATURED = 3;
    private static final int TYPE_ACTION = 4;

    static final class ActionItem {
        final int iconRes;
        final String title;
        final String subtitle;
        final boolean accent;
        final Runnable onClick;

        ActionItem(int iconRes, String title, String subtitle, boolean accent, Runnable onClick) {
            this.iconRes = iconRes;
            this.title = title != null ? title : "";
            this.subtitle = subtitle != null ? subtitle : "";
            this.accent = accent;
            this.onClick = onClick;
        }
    }

    interface Callbacks {
        void onBrowseClick(NixStoreLogic.PkgRow row);
        void onFeaturedClick(StoreFeaturedLogic.FeaturedItem item);
        void onInstalledClick(NixStoreLogic.InstalledPkg pkg);
        void onInstalledRemove(NixStoreLogic.InstalledPkg pkg);
        void onWhitelistRemove(String attr);
    }

    private final StoreActivity act;
    private final UiKit.Palette p;
    private final Callbacks cb;

    private int activeTab = TAB_BROWSE;
    private boolean curatedBrowseMode;
    private List<NixStoreLogic.PkgRow> browseRows = Collections.emptyList();
    private List<StoreFeaturedLogic.FeaturedItem> featuredRows = Collections.emptyList();
    private List<ActionItem> browseActions = Collections.emptyList();
    private List<NixStoreLogic.InstalledPkg> installedRows = Collections.emptyList();
    private List<String> whitelistRows = Collections.emptyList();
    private Map<String, NixStoreLogic.InstalledPkg> installedByAttr = Collections.emptyMap();
    private Map<String, NixStoreLogic.InstalledPkg> installedBySourceAttr = Collections.emptyMap();
    private Map<String, NixStoreRepo.UpdateInfo> installedUpdates = Collections.emptyMap();
    private Set<String> whitelist = Collections.emptySet();
    private Map<String, String> sourceNames = Collections.emptyMap();

    StoreListAdapter(StoreActivity act, UiKit.Palette p, Callbacks cb) {
        this.act = act;
        this.p = p;
        this.cb = cb;
    }

    void updateData(int activeTab,
                    boolean curatedBrowseMode,
                    List<NixStoreLogic.PkgRow> browseRows,
                    List<StoreFeaturedLogic.FeaturedItem> featuredRows,
                    List<ActionItem> browseActions,
                    List<NixStoreLogic.InstalledPkg> installedRows,
                    List<String> whitelistRows,
                    Map<String, NixStoreLogic.InstalledPkg> installedByAttr,
                    Map<String, NixStoreLogic.InstalledPkg> installedBySourceAttr,
                    Map<String, NixStoreRepo.UpdateInfo> installedUpdates,
                    Set<String> whitelist,
                    Map<String, String> sourceNames) {
        this.activeTab = activeTab;
        this.curatedBrowseMode = curatedBrowseMode;
        this.browseRows = browseRows != null ? browseRows : Collections.emptyList();
        this.featuredRows = featuredRows != null ? featuredRows : Collections.emptyList();
        this.browseActions = browseActions != null ? browseActions : Collections.emptyList();
        this.installedRows = installedRows != null ? installedRows : Collections.emptyList();
        this.whitelistRows = whitelistRows != null ? whitelistRows : Collections.emptyList();
        this.installedByAttr = installedByAttr != null ? installedByAttr : Collections.emptyMap();
        this.installedBySourceAttr = installedBySourceAttr != null ? installedBySourceAttr : Collections.emptyMap();
        this.installedUpdates = installedUpdates != null ? installedUpdates : Collections.emptyMap();
        this.whitelist = whitelist != null ? whitelist : Collections.emptySet();
        this.sourceNames = sourceNames != null ? sourceNames : Collections.emptyMap();
        notifyDataSetChanged();
    }

    @Override public int getViewTypeCount() { return 5; }

    @Override public int getItemViewType(int pos) {
        if (activeTab == TAB_INSTALLED) return TYPE_INSTALLED;
        if (activeTab == TAB_WHITELIST) return TYPE_WHITELIST;
        if (!curatedBrowseMode) return TYPE_BROWSE;
        return pos < featuredRows.size() ? TYPE_FEATURED : TYPE_ACTION;
    }

    @Override public int getCount() {
        if (activeTab == TAB_BROWSE) {
            return curatedBrowseMode ? (featuredRows.size() + browseActions.size()) : browseRows.size();
        }
        if (activeTab == TAB_INSTALLED) return installedRows.size();
        return whitelistRows.size();
    }

    @Override public Object getItem(int pos) {
        if (activeTab == TAB_BROWSE) {
            if (!curatedBrowseMode) return browseRows.get(pos);
            return pos < featuredRows.size()
                ? featuredRows.get(pos)
                : browseActions.get(pos - featuredRows.size());
        }
        if (activeTab == TAB_INSTALLED) return installedRows.get(pos);
        return whitelistRows.get(pos);
    }

    @Override public long getItemId(int pos) { return pos; }

    @Override public View getView(int pos, View convertView, ViewGroup parent) {
        int type = getItemViewType(pos);
        if (type == TYPE_BROWSE) return bindBrowse(browseRows.get(pos), convertView);
        if (type == TYPE_FEATURED) return bindFeatured(featuredRows.get(pos), convertView);
        if (type == TYPE_ACTION) return bindAction(browseActions.get(pos - featuredRows.size()), convertView);
        if (type == TYPE_INSTALLED) return bindInstalled(installedRows.get(pos), convertView);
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

    private boolean isFeaturedInstalled(StoreFeaturedLogic.FeaturedItem item) {
        if (installedBySourceAttr.containsKey(item.sourceId + "#" + item.attr)) return true;
        NixStoreLogic.InstalledPkg byAttr = installedByAttr.get(item.attr);
        return byAttr != null && (!byAttr.isManaged() || item.sourceId.equals(byAttr.sourceId));
    }

    private View bindFeatured(StoreFeaturedLogic.FeaturedItem item, View convertView) {
        FeaturedHolder h;
        if (convertView != null && convertView.getTag() instanceof FeaturedHolder) {
            h = (FeaturedHolder) convertView.getTag();
        } else {
            h = new FeaturedHolder();
            convertView = h.wrap;
            convertView.setTag(h);
        }
        boolean zh = I18n.isChinese();
        String title = item.displayName(zh);
        h.nameTv.setText(title);
        boolean showSource = !NixStoreLogic.DEFAULT_SOURCE_ID.equals(item.sourceId);
        if (showSource) {
            String srcLabel = sourceNames.getOrDefault(item.sourceId, item.sourceId);
            h.sourcePillTv.setText(srcLabel);
            h.sourcePill.setVisibility(View.VISIBLE);
        } else {
            h.sourcePill.setVisibility(View.GONE);
        }
        h.unfreePill.setVisibility(item.unfree ? View.VISIBLE : View.GONE);
        h.whitelistPill.setVisibility(whitelist.contains(item.attr) ? View.VISIBLE : View.GONE);
        h.installedPill.setVisibility(isFeaturedInstalled(item) ? View.VISIBLE : View.GONE);
        boolean showAttr = !item.attr.equalsIgnoreCase(title);
        h.attrTv.setText(showAttr ? item.attr : "");
        h.attrTv.setVisibility(showAttr ? View.VISIBLE : View.GONE);
        String desc = item.displayDescription(zh);
        h.descTv.setText(desc);
        h.descTv.setVisibility(desc.isEmpty() ? View.GONE : View.VISIBLE);
        h.card.setOnClickListener(v -> cb.onFeaturedClick(item));
        return convertView;
    }

    private View bindAction(ActionItem item, View convertView) {
        ActionHolder h;
        if (convertView != null && convertView.getTag() instanceof ActionHolder) {
            h = (ActionHolder) convertView.getTag();
        } else {
            h = new ActionHolder();
            convertView = h.wrap;
            convertView.setTag(h);
        }
        h.icon.setImageResource(item.iconRes);
        h.icon.setImageTintList(ColorStateList.valueOf(item.accent ? p.accentText : p.textSecondary));
        h.iconBadge.setBackground(item.accent ? h.accentBadgeBg : h.mutedBadgeBg);
        h.titleTv.setText(item.title);
        h.titleTv.setTextColor(item.accent ? p.accentText : p.textPrimary);
        boolean hasSub = !item.subtitle.isEmpty();
        h.subTv.setText(hasSub ? item.subtitle : "");
        h.subTv.setVisibility(hasSub ? View.VISIBLE : View.GONE);
        h.card.setBackground(item.accent ? h.accentCardBg : h.surfaceCardBg);
        h.card.setOnClickListener(v -> {
            if (item.onClick != null) item.onClick.run();
        });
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

            fhsPill = UiKit.pill(act, "FHS", p.surfaceMuted, p.textSecondary, 0, 18, 10f, 999f);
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

    private final class FeaturedHolder {
        final LinearLayout wrap = cardWrapper();
        final LinearLayout card = cardBody();
        final TextView nameTv;
        final LinearLayout sourcePill;
        final TextView sourcePillTv;
        final LinearLayout unfreePill;
        final LinearLayout whitelistPill;
        final LinearLayout installedPill;
        final TextView attrTv;
        final TextView descTv;

        FeaturedHolder() {
            LinearLayout col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);

            LinearLayout top = new LinearLayout(act);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            nameTv = UiKit.text(act, "", 14.5f, p.textPrimary, UiKit.SANS_MED);
            UiKit.ellipsizeSingle(nameTv);
            top.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            sourcePill = UiKit.pill(act, "", p.accentSoft, p.accentText, 0, 18, 10f, 999f);
            sourcePillTv = (TextView) sourcePill.getChildAt(0);
            UiKit.ellipsizeSingle(sourcePillTv);
            sourcePillTv.setMaxWidth(dp(110));
            top.addView(sourcePill, UiKit.lpWrap(act, 6, 0, 0, 0));

            unfreePill = UiKit.pill(act, "unfree", p.dangerSoft, p.danger, 0, 18, 10f, 999f);
            top.addView(unfreePill, UiKit.lpWrap(act, 5, 0, 0, 0));

            whitelistPill = UiKit.pill(act, I18n.t(S.store_tab_whitelist), p.accentSoft, p.accentText, 0, 18, 10f, 999f);
            top.addView(whitelistPill, UiKit.lpWrap(act, 5, 0, 0, 0));

            installedPill = UiKit.pill(act, I18n.t(S.store_badge_installed), p.greenPill, p.greenPillText, 0, 18, 10f, 999f);
            top.addView(installedPill, UiKit.lpWrap(act, 5, 0, 0, 0));
            col.addView(top);

            attrTv = UiKit.text(act, "", 11.5f, p.textTertiary, Typeface.MONOSPACE);
            UiKit.ellipsizeSingle(attrTv);
            attrTv.setPadding(0, dp(2), 0, 0);
            col.addView(attrTv);

            descTv = UiKit.text(act, "", 12.5f, p.textSecondary, UiKit.SANS);
            descTv.setMaxLines(2);
            descTv.setEllipsize(TextUtils.TruncateAt.END);
            descTv.setPadding(0, dp(3), 0, 0);
            col.addView(descTv);

            card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            wrap.addView(card, UiKit.lpMatchWrap(act, 0, 0));
        }
    }

    private final class ActionHolder {
        final LinearLayout wrap = cardWrapper();
        final LinearLayout card = cardBody();
        final LinearLayout iconBadge;
        final ImageView icon;
        final TextView titleTv;
        final TextView subTv;
        final Drawable accentBadgeBg = UiKit.roundRect(act, p.accentSoft, 10f);
        final Drawable mutedBadgeBg = UiKit.roundRect(act, p.surfaceMuted, 10f);
        final Drawable accentCardBg = UiKit.rippleRound(act, p.surface, p.accentPressed, 14f);
        final Drawable surfaceCardBg = UiKit.rippleRound(act, p.surface, p.surfacePressed, 14f);

        ActionHolder() {
            iconBadge = new LinearLayout(act);
            iconBadge.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(34), dp(34));
            blp.setMarginEnd(dp(11));
            icon = new ImageView(act);
            iconBadge.addView(icon, new LinearLayout.LayoutParams(dp(18), dp(18)));
            card.addView(iconBadge, blp);

            LinearLayout col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);
            titleTv = UiKit.text(act, "", 14f, p.textPrimary, UiKit.SANS_MED);
            col.addView(titleTv);
            subTv = UiKit.text(act, "", 12f, p.textSecondary, UiKit.SANS);
            subTv.setPadding(0, dp(2), 0, 0);
            col.addView(subTv);
            card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(UiKit.chevron(act, p), UiKit.lpWrap(act, 6, 0, 0, 0));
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
