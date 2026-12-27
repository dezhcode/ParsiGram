package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * Local organization only. Saved Messages remains the source of truth for media,
 * access hashes and expiring file references. Never duplicate the payload here.
 * Keys are scoped to one account and its self dialog. Run on the UI thread.
 */
public final class SavedSpaceStore {
    private static final String PLACE = "place.";
    private static final String MEDIA = "media.";
    private static final String LABEL = "label.";
    private static final String NODE = "node.";
    private final SharedPreferences prefs;
    private final TreeMap<Integer, Folder> folders = new TreeMap<>();

    public static final class Folder {
        public final int id, parent, color;
        public final String name;

        private Folder(int id, int parent, int color, String name) {
            this.id = id;
            this.parent = parent;
            this.color = color;
            this.name = name;
        }
    }

    public static SharedPreferences preferences(int account, long self) {
        return ApplicationLoader.applicationContext.getSharedPreferences(
                "saved_space_" + account + "_" + self, Context.MODE_PRIVATE);
    }

    public SavedSpaceStore(SharedPreferences prefs, String... defaults) {
        this.prefs = prefs;
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(NODE)) continue;
            try {
                int id = Integer.parseInt(key.substring(NODE.length()));
                String[] parts = entry.getValue().toString().split(":", 3);
                if (parts.length != 3) continue;
                int parent = Integer.parseInt(parts[0]);
                if (parent >= 0 && parent < id) {
                    folders.put(id, new Folder(id, parent, Integer.parseInt(parts[1]), parts[2]));
                }
            } catch (NumberFormatException ignored) {
                // A damaged record must not prevent opening Saved Messages.
            }
        }
        if (folders.isEmpty()) {
            for (int i = 0; i < defaults.length; ++i) save(0, 0, i, defaults[i]);
        }
    }

    public Folder folder(int id) {
        return folders.get(id);
    }

    public ArrayList<Folder> children(int parent) {
        ArrayList<Folder> result = new ArrayList<>();
        for (Folder f : folders.values()) if (f.parent == parent) result.add(f);
        return result;
    }

    public String path(int id) {
        String path = "";
        for (Folder f = folder(id); f != null; f = folder(f.parent)) {
            path = f.name + (path.isEmpty() ? "" : " / " + path);
        }
        return path;
    }

    public int save(int id, int parent, int color, String raw) {
        String name = raw.trim();
        if (name.isEmpty() || (parent != 0 && folder(parent) == null)) return 0;
        if (id != 0 && (folder(id) == null || folder(id).parent != parent)) return 0;
        for (Folder f : children(parent)) {
            if (id != f.id && name.equalsIgnoreCase(f.name)) return 0;
        }
        if (id == 0) id = folders.isEmpty() ? 1 : folders.lastKey() + 1;
        Folder f = new Folder(id, parent, color, name);
        folders.put(id, f);
        prefs.edit().putString(NODE + id, parent + ":" + color + ":" + name).apply();
        return id;
    }

    public static long mediaId(TLRPC.Message message) {
        if (message == null) return 0;
        TLRPC.MessageMedia media = MessageObject.getMedia(message);
        if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) return media.document.id;
        if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null) return media.photo.id;
        return 0;
    }

    public int location(int messageId) {
        return prefs.getInt(PLACE + messageId, 0);
    }

    public String label(int messageId) {
        return prefs.getString(LABEL + messageId, "");
    }

    public void rename(int messageId, String name) {
        if (name.trim().isEmpty()) prefs.edit().remove(LABEL + messageId).apply();
        else prefs.edit().putString(LABEL + messageId, name.trim()).apply();
    }

    public void move(int messageId, int destination, long mediaId) {
        if (destination != 0 && folder(destination) == null) return;
        SharedPreferences.Editor edit = prefs.edit();
        if (destination == 0) {
            edit.remove(PLACE + messageId).remove(MEDIA + messageId);
        } else {
            edit.putInt(PLACE + messageId, destination);
            if (mediaId != 0) edit.putLong(MEDIA + messageId, mediaId);
            else edit.remove(MEDIA + messageId);
        }
        edit.apply();
    }

    // Negative client IDs exist only until Telegram acknowledges the upload.
    // Called even after the chat has closed. Duplicate acknowledgments are harmless.
    public static void confirm(SharedPreferences prefs, int localId, int serverId, long mediaId) {
        if (localId >= 0 || serverId <= 0) return;
        int target = prefs.getInt(PLACE + localId, 0);
        if (target == 0) return;
        SharedPreferences.Editor edit = prefs.edit().remove(PLACE + localId)
                .remove(MEDIA + localId).putInt(PLACE + serverId, target);
        if (mediaId != 0) edit.putLong(MEDIA + serverId, mediaId);
        edit.apply();
    }

    public void refreshMedia(int id, long value) {
        if (location(id) != 0 && prefs.getLong(MEDIA + id, 0) != value) {
            move(id, location(id), value);
        }
    }

    public void remove(int id) {
        prefs.edit().remove(PLACE + id).remove(MEDIA + id).remove(LABEL + id).apply();
    }

    public ArrayList<Integer> members(int folder) {
        ArrayList<Integer> result = new ArrayList<>();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            if (e.getKey().startsWith(PLACE) && Integer.valueOf(folder).equals(e.getValue())) {
                int id = Integer.parseInt(e.getKey().substring(PLACE.length()));
                if (id > 0) result.add(id);
            }
        }
        Collections.sort(result, Collections.reverseOrder());
        return result;
    }
}
