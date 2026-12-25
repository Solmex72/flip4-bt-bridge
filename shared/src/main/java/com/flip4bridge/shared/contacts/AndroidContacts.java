package com.flip4bridge.shared.contacts;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.telephony.PhoneNumberUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The S26+'s own Android contacts are canonical for the bridge apps: names, numbers and
 * favourites (starred) all come from ContactsContract. Contacts synced from the Flip 4 are
 * not used for display. Needs READ_CONTACTS; without it everything falls back to raw numbers.
 */
public final class AndroidContacts {
    private AndroidContacts() {}

    public static final class Number {
        public final String number;
        public final String label;   // "mobile", "home", ...
        Number(String number, String label) { this.number = number; this.label = label; }
    }

    public static final class Contact {
        public final long id;
        public final String name;
        public final boolean starred;
        public final Uri lookupUri;
        public final List<Number> numbers = new ArrayList<>();
        Contact(long id, String name, boolean starred, Uri lookupUri) {
            this.id = id; this.name = name; this.starred = starred; this.lookupUri = lookupUri;
        }
        public String primaryNumber() { return numbers.isEmpty() ? "" : numbers.get(0).number; }
    }

    private static final Map<String, String> NAME_CACHE = new HashMap<>();

    public static boolean canRead(Context c) {
        return c.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED;
    }

    /** Clears the name cache (call after the contacts permission is granted or contacts change). */
    public static void invalidate() {
        synchronized (NAME_CACHE) { NAME_CACHE.clear(); }
    }

    /** Contact name for a phone number, or null when it isn't in the phone's contacts. */
    public static String nameFor(Context c, String number) {
        if (number == null || number.trim().isEmpty() || !canRead(c)) return null;
        synchronized (NAME_CACHE) {
            if (NAME_CACHE.containsKey(number)) return NAME_CACHE.get(number);
        }
        String name = null;
        Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        try (Cursor cur = c.getContentResolver().query(uri,
                new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) name = cur.getString(0);
        } catch (RuntimeException ignored) {
        }
        synchronized (NAME_CACHE) { NAME_CACHE.put(number, name); }
        return name;
    }

    /** Contact name, else the number formatted for display. */
    public static String displayName(Context c, String number) {
        String n = nameFor(c, number);
        return n != null && !n.isEmpty() ? n : formatNumber(number);
    }

    public static String formatNumber(String number) {
        if (number == null) return "";
        String f = PhoneNumberUtils.formatNumber(number, Locale.getDefault().getCountry());
        return f != null ? f : number;
    }

    /** Every contact that has at least one phone number, sorted by name. */
    public static List<Contact> all(Context c) {
        // iOS lists names starting with a letter first and the "#" group last.
        List<Contact> letters = new ArrayList<>(), other = new ArrayList<>();
        for (Contact ct : query(c, null)) ("#".equals(sectionOf(ct.name)) ? other : letters).add(ct);
        letters.addAll(other);
        return letters;
    }

    /** Starred contacts with a phone number (the iOS Favorites list). */
    public static List<Contact> favorites(Context c) {
        return query(c, ContactsContract.CommonDataKinds.Phone.STARRED + "=1");
    }

    private static List<Contact> query(Context c, String selection) {
        List<Contact> out = new ArrayList<>();
        if (!canRead(c)) return out;
        ContentResolver cr = c.getContentResolver();
        Map<Long, Contact> byId = new LinkedHashMap<>();
        String[] proj = {
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.LABEL,
                ContactsContract.CommonDataKinds.Phone.STARRED,
                ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
        };
        try (Cursor cur = cr.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, proj, selection, null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY + " COLLATE LOCALIZED ASC")) {
            if (cur == null) return out;
            while (cur.moveToNext()) {
                long id = cur.getLong(0);
                String name = cur.getString(1);
                String num = cur.getString(2);
                if (num == null || num.trim().isEmpty()) continue;
                Contact ct = byId.get(id);
                if (ct == null) {
                    Uri lookup = ContactsContract.Contacts.getLookupUri(id, cur.getString(6));
                    ct = new Contact(id, name == null || name.isEmpty() ? formatNumber(num) : name, cur.getInt(5) == 1, lookup);
                    byId.put(id, ct);
                }
                String label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(c.getResources(), cur.getInt(3), cur.getString(4)).toString();
                boolean dup = false;
                for (Number n : ct.numbers) {
                    if (PhoneNumberUtils.compare(n.number, num)) { dup = true; break; }
                }
                if (!dup) ct.numbers.add(new Number(num, label.toLowerCase(Locale.getDefault())));
            }
        } catch (RuntimeException ignored) {
        }
        out.addAll(byId.values());
        return out;
    }

    /** First letter for the iOS section header ("#" for non-letters). */
    public static String sectionOf(String name) {
        if (name == null || name.isEmpty()) return "#";
        char ch = Character.toUpperCase(name.charAt(0));
        return Character.isLetter(ch) ? String.valueOf(ch) : "#";
    }
}
