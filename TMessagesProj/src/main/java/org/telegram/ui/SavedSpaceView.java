package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.ui.Components.LayoutHelper.MATCH_PARENT;
import static org.telegram.ui.Components.LayoutHelper.WRAP_CONTENT;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SavedSpaceStore;
import org.telegram.messenger.SavedSpaceStore.Folder;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.SharedDocumentCell;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CombinedDrawable;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ScrollSlidingTextTabStrip;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.TreeMap;

/** Organizer for the self chat. The host still owns its action bar, composer and send pipeline. */
final class SavedSpaceView extends LinearLayout {
    static final int TAB_HEIGHT = 56;
    private static final int PAGE = 80;
    private static final int HOME = -1, ALL = 8;
    private static final int[] TYPES = {
        R.string.ParsiSpaceImages, R.string.ParsiSpaceVideos, R.string.ParsiSpaceMusic, R.string.ParsiSpaceFiles,
        R.string.ParsiSpaceNotes, R.string.ParsiSpaceVoice, R.string.ParsiSpaceLinks, R.string.ParsiSpaceOther
    };
    private static final int[] ICONS = {
        R.drawable.msg_photos, R.drawable.msg_video, R.drawable.search_music_filled, R.drawable.msg_sendfile,
        R.drawable.msg_msgbubble, R.drawable.search_voice_filled, R.drawable.msg_link, R.drawable.ic_ab_other
    };
    private static final int[] COLORS = {
        Theme.key_avatar_backgroundBlue, Theme.key_avatar_backgroundGreen, Theme.key_avatar_backgroundOrange,
        Theme.key_avatar_backgroundViolet, Theme.key_avatar_backgroundPink, Theme.key_avatar_backgroundCyan
    };
    private static final int[] COLOR_NAMES = {
        R.string.ParsiSpaceBlue, R.string.ParsiSpaceGreen, R.string.ParsiSpaceOrange,
        R.string.ParsiSpacePurple, R.string.ParsiSpacePink, R.string.ParsiSpaceCyan
    };
    private static final int[] CATEGORY_COLORS = {0, 4, 3, 1, 0, 5, 2, 3};

    private final Context strings;
    private final ChatActivity host;
    private final int account;
    private final long self;
    private final Theme.ResourcesProvider theme;
    private final SavedSpaceStore store;
    private final ScrollSlidingTextTabStrip tabs;
    private final RecyclerListView list;
    private final ArrayList<BlurredBackgroundDrawable> panels = new ArrayList<>();
    private final ArrayList<Row> rows = new ArrayList<>();
    private final TreeMap<Integer, MessageObject> messages = new TreeMap<>(Collections.reverseOrder());
    private final HashSet<Integer> deleted = new HashSet<>();
    private final Runnable layoutChanged;
    private int folder, offset;
    private int filter = HOME;
    private String query = "";
    private boolean loading, exhausted, failed, disposed, grid = true, browsing;
    private final HashSet<Integer> fetching = new HashSet<>();
    private int generation;

    SavedSpaceView(Context context, ChatActivity host, boolean startInSpace, Runnable layoutChanged) {
        super(context);
        Configuration config = new Configuration(context.getResources().getConfiguration());
        config.setLocale(LocaleController.getInstance().getCurrentLocale());
        strings = context.createConfigurationContext(config);
        this.host = host;
        this.layoutChanged = layoutChanged;
        account = host.getCurrentAccount();
        self = host.getDialogId();
        theme = host.getResourceProvider();
        store = new SavedSpaceStore(SavedSpaceStore.preferences(account, self),
                getString(R.string.ParsiSpacePersonal), getString(R.string.ParsiSpaceProjects),
                getString(R.string.ParsiSpaceMedia));
        setOrientation(VERTICAL);
        setClickable(true);
        tabs = new ScrollSlidingTextTabStrip(context, theme);
        tabs.setUseSameWidth(true);
        tabs.setColors(Theme.key_profile_tabSelectedLine, Theme.key_profile_tabSelectedText,
                Theme.key_profile_tabText, Theme.key_profile_tabSelector);
        tabs.addTextTab(0, getString(R.string.ParsiSpaceTitle));
        tabs.addTextTab(1, getString(R.string.ParsiSpaceChat));
        tabs.finishAddingTabs();
        tabs.setDelegate(new ScrollSlidingTextTabStrip.ScrollSlidingTabStripDelegate() {
            @Override public void onPageSelected(int page, boolean forward) {
                switchMode(page == 0);
            }
            @Override public void onPageScrolled(float progress) {}
        });
        // The tab strip sizes the glass and clips its indicator seven dp inside its bounds.
        tabs.setBlurredBackground(host.getGlassHintFactory().create(tabs,
                BlurredBackgroundProviderImpl.topPanelChatActivity(theme)).setPadding(dp(7)));
        addView(tabs, LayoutHelper.createLinear(MATCH_PARENT, TAB_HEIGHT, 4, 0, 4, 0));
        list = new RecyclerListView(context, theme);
        list.setLayoutManager(new LinearLayoutManager(context));
        list.setAdapter(new Adapter());
        list.setItemAnimator(null);
        list.setPadding(dp(11), dp(4), dp(11), dp(14));
        list.setSelectorRadius(dp(20));
        list.addItemDecoration(new GlassSections());
        list.setClipToPadding(false);
        list.setOnItemClickListener((v, position) -> {
            if (position < 0 || position >= rows.size()) return;
            Row row = rows.get(position);
            if (row.click != null) row.click.run();
        });
        addView(list, LayoutHelper.createLinear(MATCH_PARENT, 0, 1f));
        updateTheme();
        browsing = startInSpace;
        list.setVisibility(browsing ? VISIBLE : GONE);
        tabs.setInitialTabId(browsing ? 0 : 1);
        if (browsing) loadPage();
    }

    private String getString(int resource) {
        return strings.getString(resource);
    }

    private int color(int key) {
        return Theme.getColor(key, theme);
    }

    void updateTheme() {
        // The chat list is GONE while browsing. Leave its actual wallpaper visible.
        for (BlurredBackgroundDrawable panel : panels) panel.updateColors();
        list.setSelectorDrawableColor(color(Theme.key_listSelector));
        tabs.updateColors();
        list.getAdapter().notifyDataSetChanged();
    }

    private boolean startsPanel(int index) {
        int type = rows.get(index).type;
        return index == 0 || type == HEADER || type == NOTE || type == TOOLS;
    }

    // Draw one continuous surface per section, never a new glass layer per message.
    // Clip long, partially visible sections outside the viewport so their corners
    // don't follow the first and last recycled cells during a scroll.
    private final class GlassSections extends RecyclerView.ItemDecoration {
        @Override public void onDraw(Canvas canvas, RecyclerView parent, RecyclerView.State state) {
            int used = 0, first = -1, last = -1, top = 0, bottom = 0;
            for (int i = 0; i <= parent.getChildCount(); i++) {
                View child = parent.getChildAt(i);
                int p = child == null ? -1 : parent.getChildAdapterPosition(child);
                if (child != null && (p < 0 || p >= rows.size())) continue;
                if (first >= 0 && (child == null || startsPanel(p))) {
                    if (used == panels.size()) {
                        panels.add(host.getGlassHintFactory().create(list,
                                BlurredBackgroundProviderImpl.frostedSheet(theme)).setRadius(dp(22)));
                    }
                    BlurredBackgroundDrawable panel = panels.get(used++);
                    if (!startsPanel(first)) top = Math.min(top, -dp(28));
                    if (last + 1 < rows.size() && !startsPanel(last + 1)) {
                        bottom = Math.max(bottom, parent.getHeight() + dp(28));
                    }
                    panel.setBounds(parent.getPaddingLeft(), top,
                            parent.getWidth() - parent.getPaddingRight(), bottom);
                    panel.draw(canvas);
                    first = -1;
                }
                if (child != null) {
                    if (first < 0) {
                        first = p;
                        top = child.getTop();
                    }
                    bottom = child.getBottom();
                    last = p;
                }
            }
            for (int i = used; i < panels.size(); i++) panels.get(i).setBounds(0, 0, 0, 0);
        }
    }

    boolean active() {
        return browsing && getVisibility() == VISIBLE && !disposed;
    }

    void dispose() {
        disposed = true;
        generation++;
    }

    void sidebarChanged(boolean nested) {
        // ChatActivity replaces its network request GUID when navigating topics.
        generation++;
        fetching.clear();
        loading = false;
        setVisibility(nested ? GONE : VISIBLE);
        layoutChanged.run();
        if (!nested && browsing) {
            if (offset == 0 && !exhausted) loadPage();
            if (folder != 0) loadFolder();
        }
    }

    void switchMode(boolean space) {
        browsing = space;
        if (tabs.getCurrentTabId() != (space ? 0 : 1)) tabs.setInitialTabId(space ? 0 : 1);
        list.setVisibility(space ? VISIBLE : GONE);
        if (space && offset == 0 && !loading && !exhausted) loadPage();
        else refresh();
        requestLayout();
        layoutChanged.run();
    }

    boolean back(boolean invoked) {
        if (!active() || folder == 0 && filter == HOME && query.isEmpty()) return false;
        if (invoked) {
            if (!query.isEmpty() || filter != HOME) navigate(folder, HOME, "");
            else navigate(store.folder(folder).parent, HOME, "");
        }
        return true;
    }

    private void navigate(int target, int type, String term) {
        folder = target;
        filter = type;
        query = term;
        refresh();
        list.scrollToPosition(0);
        if (target != 0) loadFolder();
    }

    // Only the active composer can assign a pending local message. Remote and
    // scheduled messages must never inherit the folder being viewed.
    void accept(ArrayList<MessageObject> incoming, boolean outgoing) {
        for (MessageObject m : incoming) {
            if (m == null || m.messageOwner == null || m.getDialogId() != self) continue;
            if (m.getId() < 0) {
                if (outgoing && active() && !host.isPaused() && folder != 0 && m.isOut() && m.isSending()) {
                    store.move(m.getId(), folder, 0);
                }
            } else {
                put(m);
            }
        }
        refresh();
    }

    private void put(MessageObject m) {
        if (m.getId() <= 0 || deleted.contains(m.getId()) || m.getDialogId() != self ||
                !(m.messageOwner instanceof TLRPC.TL_message) || m.scheduled) return;
        messages.put(m.getId(), m);
        store.refreshMedia(m.getId(), SavedSpaceStore.mediaId(m.messageOwner));
    }

    void confirmed(int id, TLRPC.Message message) {
        if (message != null && message.id == id) {
            put(new MessageObject(account, message, false, false));
            refresh();
        } else if (id > 0) {
            ArrayList<Integer> ids = new ArrayList<>();
            ids.add(id);
            requestIds(ids);
        }
    }

    void remove(ArrayList<Integer> ids) {
        for (int id : ids) {
            deleted.add(id);
            messages.remove(id);
            store.remove(id);
        }
        refresh();
    }

    private void loadPage() {
        if (loading || exhausted || disposed) return;
        loading = true;
        failed = false;
        refresh();
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = MessagesController.getInstance(account).getInputPeer(self);
        req.limit = PAGE;
        req.offset_id = offset;
        request(req, null);
    }

    // A folder may reference old messages outside the current history page.
    private void loadFolder() {
        ArrayList<Integer> missing = new ArrayList<>();
        for (int id : store.members(folder)) {
            if (!messages.containsKey(id) && !fetching.contains(id)) missing.add(id);
            if (missing.size() == PAGE) break;
        }
        if (!missing.isEmpty()) {
            requestIds(missing);
            refresh();
        }
    }

    private void requestIds(ArrayList<Integer> ids) {
        fetching.addAll(ids);
        TLRPC.TL_messages_getMessages req = new TLRPC.TL_messages_getMessages();
        req.id.addAll(ids);
        request(req, ids);
    }

    private void request(TLObject req, ArrayList<Integer> ids) {
        ConnectionsManager cm = ConnectionsManager.getInstance(account);
        int token = generation;
        int requestId = cm.sendRequest(req, (result, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (disposed || generation != token || UserConfig.getInstance(account).getClientUserId() != self) return;
            if (ids == null) loading = false;
            else fetching.removeAll(ids);
            if (error != null || !(result instanceof TLRPC.messages_Messages)) {
                failed = true;
                refresh();
                return;
            }
            failed = false;
            TLRPC.messages_Messages page = (TLRPC.messages_Messages) result;
            MessagesController controller = MessagesController.getInstance(account);
            controller.putUsers(page.users, false);
            controller.putChats(page.chats, false);
            int next = offset;
            for (TLRPC.Message m : page.messages) {
                if (m.id <= 0) continue;
                if (ids == null && (next == 0 || m.id < next)) next = m.id;
                if (m instanceof TLRPC.TL_messageEmpty) {
                    if (ids != null && ids.contains(m.id) && !messages.containsKey(m.id)) store.remove(m.id);
                    continue;
                }
                if (MessageObject.getDialogId(m) != self) continue;
                MessageObject existing = messages.get(m.id);
                if (existing != null && existing.messageOwner.edit_date > m.edit_date) continue;
                put(new MessageObject(account, m, false, false));
            }
            if (ids == null) {
                exhausted = next == offset || page.messages.isEmpty() || page instanceof TLRPC.TL_messages_messages;
                offset = next;
            }
            refresh();
        }));
        cm.bindRequestToGuid(requestId, host.getClassGuid());
    }

    private static int category(MessageObject m) {
        TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        if (media instanceof TLRPC.TL_messageMediaPhoto) return 0;
        if (media instanceof TLRPC.TL_messageMediaDocument) {
            if (m.isSticker() || m.isAnimatedSticker() || m.isGif()) return 7;
            if (m.isVideo() || m.isRoundVideo()) return 1;
            if (m.isMusic()) return 2;
            if (m.isVoice()) return 5;
            return 3;
        }
        if (media instanceof TLRPC.TL_messageMediaWebPage) return 6;
        if (m.isMediaEmpty()) {
            for (TLRPC.MessageEntity e : m.messageOwner.entities) {
                if (e instanceof TLRPC.TL_messageEntityUrl || e instanceof TLRPC.TL_messageEntityTextUrl) return 6;
            }
            return 4;
        }
        return 7;
    }

    private String original(MessageObject m) {
        TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
            String name = FileLoader.getDocumentFileName(media.document);
            if (!TextUtils.isEmpty(name)) return name;
        }
        return TextUtils.isEmpty(m.messageOwner.message) ? getString(TYPES[category(m)]) : m.messageOwner.message;
    }

    private String title(MessageObject m) {
        String alias = store.label(m.getId());
        return alias.isEmpty() ? original(m) : alias;
    }

    private boolean matches(MessageObject m) {
        if (folder != 0 && store.location(m.getId()) != folder) return false;
        if (filter >= 0 && filter < ALL && category(m) != filter) return false;
        if (query.isEmpty()) return true;
        long media = SavedSpaceStore.mediaId(m.messageOwner);
        return (media != 0 && Long.toString(media).contains(query))
                || Integer.toString(m.getId()).contains(query)
                || normalize(title(m)).contains(query) || normalize(original(m)).contains(query)
                || normalize(m.messageOwner.message).contains(query);
    }

    private static String normalize(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replace('ي', 'ی').replace('ك', 'ک').trim();
    }

    private static final int HEADER = 0, ACTION = 1, FILE = 2, GRID = 3, FOLDER = 4, MESSAGE = 5, NOTE = 6, TOOLS = 7, STATUS = 8;

    private static class Row {
        final int type;
        String text, value;
        int icon, tint;
        Runnable click;
        MessageObject message;
        ArrayList<Row> tiles;

        Row(int type, String text, int icon, Runnable click) {
            this.type = type;
            this.text = text;
            this.icon = icon;
            this.click = click;
        }
    }

    private void header(int res) {
        rows.add(new Row(HEADER, getString(res), 0, null));
    }

    private void action(int res, int icon, Runnable click) {
        rows.add(new Row(ACTION, getString(res), icon, click));
    }

    private void tiles(ArrayList<Row> children, int columns) {
        for (int i = 0; i < children.size(); i += columns) {
            Row row = new Row(GRID, "", columns, null);
            row.tiles = new ArrayList<>(children.subList(i, Math.min(i + columns, children.size())));
            rows.add(row);
        }
    }

    // Localize only the original preset labels, keeping saved names and IDs intact.
    private String displayName(Folder f) {
        if (f.parent == 0) {
            if (f.id == 1 && "Personal".equals(f.name)) return getString(R.string.ParsiSpacePersonal);
            if (f.id == 2 && "Projects".equals(f.name)) return getString(R.string.ParsiSpaceProjects);
            if (f.id == 3 && "Media and entertainment".equals(f.name)) return getString(R.string.ParsiSpaceMedia);
        }
        return f.name;
    }

    private String displayPath(int id) {
        String path = "";
        for (Folder f = store.folder(id); f != null; f = store.folder(f.parent)) {
            path = displayName(f) + (path.isEmpty() ? "" : " / " + path);
        }
        return path;
    }

    private void refresh() {
        if (!active()) return;
        if (list.isComputingLayout()) {
            list.post(this::refresh);
            return;
        }
        rows.clear();
        boolean home = folder == 0 && filter == HOME && query.isEmpty();
        if (home) {
            header(R.string.ParsiSpaceCategories);
            ArrayList<Row> categories = new ArrayList<>();
            for (int i = 0; i < TYPES.length; i++) {
                final int type = i;
                Row row = new Row(ACTION, getString(TYPES[i]), ICONS[i], () -> navigate(0, type, ""));
                row.tint = CATEGORY_COLORS[i];
                categories.add(row);
            }
            tiles(categories, 4);
        } else {
            rows.add(new Row(ACTION, folder == 0 ? getString(R.string.ParsiSpaceTitle) : displayPath(folder),
                    R.drawable.ic_ab_back, () -> back(true)));
        }
        int firstTool = rows.size();
        if (filter == HOME && query.isEmpty()) {
            header(home ? R.string.ParsiSpaceDrives : R.string.ParsiSpaceFolders);
            ArrayList<Row> children = new ArrayList<>();
            int drive = 0;
            for (Folder f : store.children(folder)) {
                String name = displayName(f);
                if (home && drive < 24) name += "  \u2066(" + (char) ('C' + drive++) + ":)\u2069";
                Row row = new Row(FOLDER, name, home ? R.drawable.files_storage : R.drawable.files_folder,
                        () -> navigate(f.id, HOME, ""));
                row.tint = f.color;
                row.value = Integer.toString(store.children(f.id).size()) + " " + getString(R.string.ParsiSpaceFolders);
                children.add(row);
            }
            if (!home && grid) tiles(children, 3);
            else rows.addAll(children);
            firstTool = rows.size();
            action(home ? R.string.ParsiSpaceNewDrive : R.string.ParsiSpaceNewFolder,
                    R.drawable.msg_addfolder, () -> editFolder(null));
            if (!home) {
                action(R.string.ParsiSpaceRename, R.drawable.msg_edit, () -> editFolder(store.folder(folder)));
                action(grid ? R.string.ParsiSpaceList : R.string.ParsiSpaceGrid, R.drawable.msg_folders, () -> {
                    grid = !grid;
                    refresh();
                });
            }
        }
        action(R.string.ParsiSpaceFind, R.drawable.msg_search, () ->
                prompt(getString(R.string.ParsiSpaceSearch), query, text -> navigate(folder, ALL, normalize(text))));
        if (home) action(R.string.ParsiSpaceAll, R.drawable.msg_sendfile, () -> navigate(0, ALL, ""));
        if (rows.size() > firstTool + 1) {
            Row tools = new Row(TOOLS, "", rows.size() - firstTool, null);
            tools.tiles = new ArrayList<>(rows.subList(firstTool, rows.size()));
            rows.subList(firstTool, rows.size()).clear();
            rows.add(tools);
        }
        header(!query.isEmpty() ? R.string.ParsiSpaceResults : home ? R.string.ParsiSpaceRecent :
                filter == ALL ? R.string.ParsiSpaceAll : filter >= 0 ? TYPES[filter] : R.string.ParsiSpaceContents);
        int count = 0;
        for (MessageObject m : messages.values()) {
            if (!matches(m)) continue;
            boolean doc = MessageObject.getMedia(m.messageOwner) instanceof TLRPC.TL_messageMediaDocument
                    && m.getDocument() != null && store.label(m.getId()).isEmpty();
            Row row = new Row(doc ? FILE : MESSAGE, null, 0, () -> details(m));
            row.message = m;
            rows.add(row);
            if (++count == 10 && home) break;
        }
        if (count == 0 && !loading && !failed && fetching.isEmpty()) rows.add(new Row(STATUS, getString(R.string.ParsiSpaceNoItems), 0, null));
        if (folder != 0) {
            for (int id : store.members(folder)) {
                if (!messages.containsKey(id)) {
                    if (fetching.contains(id)) {
                        rows.add(new Row(STATUS, getString(R.string.ParsiSpaceLoading), 0, null));
                        break;
                    }
                    action(failed ? R.string.ParsiSpaceRetry : R.string.ParsiSpaceFolderMore,
                            R.drawable.msg_download, this::loadFolder);
                    break;
                }
            }
        } else if (loading) {
            rows.add(new Row(STATUS, getString(R.string.ParsiSpaceLoading), 0, null));
        } else if (!exhausted && (!home || failed)) {
            action(failed ? R.string.ParsiSpaceRetry : R.string.ParsiSpaceMore, R.drawable.msg_download, this::loadPage);
        }
        if (home) rows.add(new Row(NOTE, getString(R.string.ParsiSpaceLocal), 0, null));
        list.getAdapter().notifyDataSetChanged();
    }

    private void bindGrid(LinearLayout line, Row row) {
        boolean tools = row.type == TOOLS;
        line.removeAllViews();
        line.setPadding(dp(4), dp(tools ? 4 : 1), dp(4), dp(4));
        line.setLayoutDirection(LocaleController.isRTL ? LAYOUT_DIRECTION_RTL : LAYOUT_DIRECTION_LTR);
        for (int i = 0; i < row.icon; i++) {
            TextView tile = new TextView(getContext());
            line.addView(tile, LayoutHelper.createLinear(0, tools ? 66 : 78, 1f));
            if (i >= row.tiles.size()) continue;
            Row item = row.tiles.get(i);
            tile.setText(item.text);
            tile.setMaxLines(tools ? 2 : 1);
            tile.setContentDescription(item.text);
            tile.setEllipsize(TextUtils.TruncateAt.END);
            tile.setGravity(Gravity.CENTER);
            tile.setTextSize(TypedValue.COMPLEX_UNIT_DIP, tools ? 12 : 13);
            int accent = color(Theme.key_windowBackgroundWhiteBlueText);
            tile.setTextColor(tools ? accent : color(Theme.key_windowBackgroundWhiteBlackText));
            tile.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(18), 0,
                    color(Theme.key_listSelector), 0xff000000));
            Drawable glyph = getResources().getDrawable(item.icon).mutate();
            glyph.setTint(tools ? accent : color(Theme.key_avatar_text));
            Drawable icon = glyph;
            if (!tools) {
                int tint = color(COLORS[item.tint]);
                GradientDrawable lens = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                        new int[]{tint, Theme.multAlpha(tint, .68f)});
                lens.setShape(GradientDrawable.OVAL);
                lens.setSize(dp(40), dp(40));
                lens.setStroke(dp(1), Theme.multAlpha(color(Theme.key_avatar_text), .24f));
                icon = new CombinedDrawable(lens, glyph);
            }
            int size = dp(tools ? 23 : 40);
            icon.setBounds(0, 0, size, size);
            tile.setCompoundDrawables(null, icon, null, null);
            tile.setCompoundDrawablePadding(dp(5));
            tile.setOnClickListener(v -> item.click.run());
        }
    }

    private final class Adapter extends RecyclerListView.SelectionAdapter {
        @Override public int getItemCount() { return rows.size(); }
        @Override public int getItemViewType(int position) { return rows.get(position).type; }
        @Override public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int p = holder.getAdapterPosition();
            return p >= 0 && p < rows.size() && rows.get(p).click != null;
        }

        @Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int type) {
            Context c = parent.getContext();
            View cell;
            if (type == STATUS || type == NOTE) {
                TextView status = new TextView(c);
                status.setGravity(Gravity.CENTER);
                status.setTextSize(TypedValue.COMPLEX_UNIT_DIP, type == NOTE ? 12 : 14);
                status.setPadding(dp(16), dp(12), dp(16), dp(16));
                cell = status;
            } else if (type == HEADER) cell = new HeaderCell(c, theme);
            else if (type == GRID || type == TOOLS) cell = new LinearLayout(c);
            else if (type == FILE) cell = new SharedDocumentCell(c, SharedDocumentCell.VIEW_TYPE_DEFAULT, theme);
            else cell = new TextCell(c, theme);
            cell.setLayoutParams(new RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
            return new RecyclerListView.Holder(cell);
        }

        @Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            Row row = rows.get(position);
            View cell = holder.itemView;
            boolean divider = position + 1 < rows.size() && !startsPanel(position + 1);
            RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) cell.getLayoutParams();
            lp.topMargin = position > 0 && startsPanel(position) ? dp(10) : 0;
            if (row.type == GRID || row.type == TOOLS) {
                bindGrid((LinearLayout) cell, row);
            } else if (row.type == HEADER) {
                ((HeaderCell) cell).setText(row.text);
            } else if (row.type == STATUS || row.type == NOTE) {
                TextView label = (TextView) cell;
                label.setText(row.text);
                label.setTextColor(color(Theme.key_windowBackgroundWhiteGrayText2));
            } else if (row.type == FILE) {
                // setDocument() also binds an ImageReceiver. Use Telegram's file
                // placeholder instead: browsing must not fetch even a thumbnail.
                MessageObject m = row.message;
                String name = title(m);
                int dot = name.lastIndexOf('.');
                String ext = dot > 0 && name.length() - dot <= 6 ? name.substring(dot + 1) : null;
                String subtitle = AndroidUtilities.formatFileSize(mediaSize(m)) + " · "
                        + LocaleController.formatDateTime(m.messageOwner.date, true);
                ((SharedDocumentCell) cell).setTextAndValueAndTypeAndThumb(
                        name, subtitle, ext, null, 0, divider);
            } else {
                TextCell text = (TextCell) cell;
                if (row.type == FOLDER) {
                    int tint = color(COLORS[row.tint]);
                    text.setTextAndValueAndColorfulIcon(row.text, row.value, false, row.icon, tint, tint, divider);
                } else if (row.type == MESSAGE) {
                    MessageObject m = row.message;
                    int type = category(m);
                    int tint = color(COLORS[CATEGORY_COLORS[type]]);
                    text.setTextAndValueAndColorfulIcon(title(m), LocaleController.formatDateTime(m.messageOwner.date, true),
                            false, ICONS[type], tint, tint, divider);
                } else {
                    text.setTextAndIcon(row.text, row.icon, divider);
                    text.setColors(Theme.key_windowBackgroundWhiteBlueIcon, Theme.key_windowBackgroundWhiteBlueText);
                }
            }
        }
    }

    private interface Answer { void accept(String value); }

    private void prompt(String title, String value, Answer answer) {
        EditTextBoldCursor edit = new EditTextBoldCursor(getContext());
        edit.setSingleLine();
        edit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        edit.setTextColor(color(Theme.key_dialogTextBlack));
        edit.setBackground(Theme.createEditTextDrawable(getContext(), true));
        edit.setFilters(new InputFilter[] { new InputFilter.LengthFilter(128) });
        edit.setText(value);
        edit.selectAll();
        LinearLayout wrap = new LinearLayout(getContext());
        wrap.addView(edit, LayoutHelper.createLinear(MATCH_PARENT, 48, 24, 0, 24, 0));
        AlertDialog dialog = new AlertDialog.Builder(getContext(), theme)
                .setTitle(title).setView(wrap)
                .setNegativeButton(getString(R.string.ParsiSpaceCancel), null)
                .setPositiveButton(getString(R.string.ParsiSpaceSave), (d, i) -> {
                    String result = edit.getText().toString().trim();
                    post(() -> answer.accept(result));
                }).create();
        dialog.setOnShowListener(d -> {
            edit.requestFocus();
            AndroidUtilities.showKeyboard(edit);
        });
        host.showDialog(dialog);
    }

    private void editFolder(Folder old) {
        int parent = old == null ? folder : old.parent;
        int title = old != null ? R.string.ParsiSpaceRename :
                parent == 0 ? R.string.ParsiSpaceNewDrive : R.string.ParsiSpaceNewFolder;
        prompt(getString(title), old == null ? "" : old.name, name -> {
            if (name.isEmpty()) {
                BulletinFactory.of(host).createSimpleBulletin(R.raw.chats_infotip, getString(R.string.ParsiSpaceDuplicate)).show();
                return;
            }
            String[] colors = new String[COLORS.length];
            for (int i = 0; i < colors.length; i++) colors[i] = getString(COLOR_NAMES[i]);
            host.showDialog(new BottomSheet.Builder(getContext(), false, theme)
                    .setTitle(getString(R.string.ParsiSpaceColor)).setItems(colors, (d, which) -> {
                        if (store.save(old == null ? 0 : old.id, parent, which, name) == 0) {
                            BulletinFactory.of(host).createSimpleBulletin(R.raw.chats_infotip, getString(R.string.ParsiSpaceDuplicate)).show();
                        }
                        refresh();
                    }).create());
        });
    }

    private void chooseDestination(MessageObject m, int target) {
        ArrayList<Folder> children = store.children(target);
        String[] labels = new String[children.size() + 1 + (target == 0 ? 0 : 1)];
        int[] icons = new int[labels.length];
        labels[0] = getString(target == 0 ? R.string.ParsiSpaceUnfile : R.string.ParsiSpaceHere);
        icons[0] = R.drawable.msg_folders;
        for (int i = 0; i < children.size(); i++) {
            labels[i + 1] = displayName(children.get(i));
            icons[i + 1] = R.drawable.files_folder;
        }
        if (target != 0) {
            labels[labels.length - 1] = getString(R.string.ParsiSpaceUp);
            icons[icons.length - 1] = R.drawable.ic_ab_back;
        }
        host.showDialog(new AlertDialog.Builder(getContext(), theme)
                .setTitle(target == 0 ? getString(R.string.ParsiSpaceChoose) : displayPath(target))
                .setItems(labels, icons, (d, index) -> {
                    if (index == 0) {
                        if (!messages.containsKey(m.getId())) return;
                        store.move(m.getId(), target, SavedSpaceStore.mediaId(m.messageOwner));
                        navigate(target, HOME, "");
                    } else {
                        int next = index <= children.size() ? children.get(index - 1).id : store.folder(target).parent;
                        post(() -> chooseDestination(m, next));
                    }
                }).create());
    }

    private void field(LinearLayout box, int label, String value, boolean copy) {
        if (TextUtils.isEmpty(value)) return;
        TextSettingsCell cell = new TextSettingsCell(getContext(), theme);
        cell.setBetterLayout(true);
        cell.setTextAndValue(getString(label), value, true);
        if (copy) {
            cell.setTextValueColor(color(Theme.key_windowBackgroundWhiteBlueText));
            cell.setBackground(Theme.getSelectorDrawable(false, theme));
            cell.setOnClickListener(v -> {
                if (AndroidUtilities.addToClipboard(value)) {
                    BulletinFactory.of(host).createCopyBulletin(getString(R.string.ParsiSpaceCopied)).show();
                }
            });
        }
        box.addView(cell);
    }

    private void option(LinearLayout box, BottomSheet sheet, int icon, int title, Runnable action) {
        TextCell cell = new TextCell(getContext(), theme);
        cell.setTextAndIcon(getString(title), icon, false);
        cell.setBackground(Theme.getSelectorDrawable(false, theme));
        cell.setOnClickListener(v -> {
            sheet.dismiss();
            post(action);
        });
        box.addView(cell);
    }

    private static long mediaSize(MessageObject m) {
        TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) return media.document.size;
        if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null) {
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes,
                    AndroidUtilities.getPhotoSize(true), false, null, true);
            return size == null ? 0 : size.size;
        }
        return 0;
    }

    // The only path from My Space to the file transfer API is a user tap.
    private void download(int id) {
        MessageObject m = messages.get(id);
        if (disposed || m == null || m.getDialogId() != self ||
                UserConfig.getInstance(account).getClientUserId() != self) return;
        TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        FileLoader loader = FileLoader.getInstance(account);
        if (loader.getPathToMessage(m.messageOwner).isFile()) {
            BulletinFactory.of(host).createSimpleBulletin(R.raw.contact_check,
                    getString(R.string.ParsiSpaceDownloaded)).show();
            return;
        }
        if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
            loader.loadFile(media.document, m, FileLoader.PRIORITY_NORMAL_UP, 0);
        } else if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null) {
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes,
                    AndroidUtilities.getPhotoSize(true), false, null, true);
            if (size == null) return;
            loader.loadFile(ImageLocation.getForPhoto(size, media.photo), m, null, FileLoader.PRIORITY_NORMAL_UP, 0);
        } else {
            return;
        }
        BulletinFactory.of(host).createSimpleBulletin(R.raw.chats_infotip,
                getString(R.string.ParsiSpaceDownloading)).show();
    }

    private void details(MessageObject m) {
        final int id = m.getId();
        int place = store.location(id);
        ScrollView scroll = new ScrollView(getContext());
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(VERTICAL);
        scroll.addView(box);
        BottomSheet sheet = new BottomSheet.Builder(getContext(), false, theme)
                .setTitle(title(m)).setCustomView(scroll).create();
        if (!store.label(id).isEmpty()) field(box, R.string.ParsiSpaceOriginal, original(m), false);
        field(box, R.string.ParsiSpacePath, place == 0 ? getString(R.string.ParsiSpaceRoot) : displayPath(place), false);
        TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
            field(box, R.string.ParsiSpaceType, media.document.mime_type, false);
        }
        long mediaId = SavedSpaceStore.mediaId(m.messageOwner);
        long size = mediaSize(m);
        if (size > 0) field(box, R.string.ParsiSpaceSize, AndroidUtilities.formatFileSize(size), false);
        field(box, R.string.ParsiSpaceDate, LocaleController.formatDateTime(m.messageOwner.date, true), false);
        if (mediaId != 0) {
            field(box, media instanceof TLRPC.TL_messageMediaPhoto ? R.string.ParsiSpacePhotoID :
                    R.string.ParsiSpaceFileID, Long.toString(mediaId), true);
        }
        field(box, R.string.ParsiSpaceMessageID, Integer.toString(id), true);
        if (mediaId != 0) {
            option(box, sheet, R.drawable.msg_download, R.string.ParsiSpaceDownload, () -> download(id));
        }
        option(box, sheet, R.drawable.msg_saved, R.string.ParsiSpaceShow, () -> {
            switchMode(false);
            post(() -> host.scrollToMessageId(id, 0, true, 0, true, 0));
        });
        option(box, sheet, R.drawable.msg_folders, R.string.ParsiSpaceMove, () -> chooseDestination(m, 0));
        option(box, sheet, R.drawable.files_folder, R.string.ParsiSpaceOpen, () -> navigate(place, HOME, ""));
        option(box, sheet, R.drawable.msg_edit, R.string.ParsiSpaceAlias, () ->
                prompt(getString(R.string.ParsiSpaceAlias), title(m), value -> {
                    if (!messages.containsKey(id)) return;
                    store.rename(id, value.equals(original(m)) ? "" : value);
                    refresh();
                }));
        host.showDialog(sheet);
    }
}
