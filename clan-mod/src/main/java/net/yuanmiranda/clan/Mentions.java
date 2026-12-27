package net.yuanmiranda.clan;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Whether a message is meant for a player, forgiving what people type without tab completion. */
final class Mentions {
	private Mentions() {}

	static boolean names(String message, String player) {
		String name = plain(player);
		if (name.isEmpty()) return false;
		String base = name.replaceAll("\\d+$", ""); // joy4459 is called joy
		String[] split = message.split("\\s+");
		List<String> words = new ArrayList<>();
		for (int i = 0; i < split.length; i++) {
			if (split[i].equalsIgnoreCase("@everyone") || split[i].equalsIgnoreCase("@here")) return true;
			words.add(plain(split[i]));
			if (i + 1 < split.length) words.add(plain(split[i] + split[i + 1])); // "dark knight"
		}
		for (String word : words) {
			if (word.equals(name) || base.length() >= 3 && word.equals(base)) return true;
			if (word.length() < 4) continue;
			if (name.startsWith(word)) return true; // shortened
			if (name.length() >= 5 && word.charAt(0) == name.charAt(0) && oneTypo(word, name)) return true;
		}
		return false;
	}

	private static String plain(String text) {
		return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
	}

	/** One letter wrong, missing or extra. */
	private static boolean oneTypo(String a, String b) {
		if (Math.abs(a.length() - b.length()) > 1) return false;
		int start = 0;
		while (start < a.length() && start < b.length() && a.charAt(start) == b.charAt(start)) start++;
		int end = 0;
		while (end < a.length() - start && end < b.length() - start && a.charAt(a.length() - 1 - end) == b.charAt(b.length() - 1 - end)) end++;
		return a.length() - start - end <= 1 && b.length() - start - end <= 1;
	}
}
