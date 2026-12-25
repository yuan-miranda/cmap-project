package net.yuanmiranda.clan;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** The clans and their rules. No Minecraft code here, so it can be tested on its own. */
public class Clans {
	public static final int MAX_MEMBERS = 8, MAX_DESCRIPTION = 100;
	private static final Pattern FORMATTING = Pattern.compile("&#[0-9a-fA-F]{6}|&[0-9a-fk-orA-FK-OR]");

	/** A message for the player who asked for something that is not allowed. */
	public static class Refused extends RuntimeException {
		public Refused(String message) { super(message); }
	}

	public static class Rank {
		public int id;
		public String name; // with & formatting codes
		Rank(int id, String name) { this.id = id; this.name = name; }
	}

	public static class Member {
		public String name, addedBy;
		public int rank; // a Rank id
		public long joined, lastSeen;
	}

	public static class Clan {
		public String name, createdBy;
		public String description; // may be null; with & formatting codes
		public long created;
		public boolean showRanks = true;
		public int nextRankId = 3;
		public List<Rank> ranks = new ArrayList<>(); // leader first, member last, officer ranks between
		public Map<String, Member> members = new LinkedHashMap<>(); // by player id
		public Map<String, String> requests = new LinkedHashMap<>(); // player id -> player name

		/** 0 is the leader, ranks.size() - 1 a plain member. */
		public int level(Member member) {
			for (int i = 0; i < ranks.size(); i++) if (ranks.get(i).id == member.rank) return i;
			return ranks.size() - 1;
		}

		public Rank rankOf(Member member) { return ranks.get(level(member)); }
		public boolean isLeader(String id) { return members.containsKey(id) && level(members.get(id)) == 0; }
		public boolean isOfficer(String id) { return members.containsKey(id) && level(members.get(id)) < ranks.size() - 1; }

		public Rank rank(String visibleName) {
			for (Rank rank : ranks) if (visible(rank.name).equalsIgnoreCase(visible(visibleName))) return rank;
			throw new Refused("There is no rank called " + visibleName + ".");
		}

		public String memberId(String playerName) {
			for (var entry : members.entrySet()) if (entry.getValue().name.equalsIgnoreCase(playerName)) return entry.getKey();
			throw new Refused(playerName + " is not in your clan.");
		}
	}

	public List<Clan> clans = new ArrayList<>();
	public Map<String, List<String>> mail = new LinkedHashMap<>(); // messages for players who were offline

	public static String visible(String styled) {
		return FORMATTING.matcher(styled.replace('§', '&')).replaceAll("");
	}

	/** Returns the name ready to store, or says why it cannot be used. */
	public static String checkName(String raw, int max, String what) {
		String name = raw.trim().replace('§', '&');
		String text = visible(name);
		if (!text.matches("[A-Za-z0-9]*")) throw new Refused(what + " can only use letters and numbers (formatting codes are fine).");
		if (text.length() < 2 || text.length() > max) throw new Refused(what + " must be 2 to " + max + " characters.");
		return name;
	}

	public Clan find(String visibleName) {
		for (Clan clan : clans) if (visible(clan.name).equalsIgnoreCase(visible(visibleName))) return clan;
		return null;
	}

	public Clan of(String id) {
		for (Clan clan : clans) if (clan.members.containsKey(id)) return clan;
		return null;
	}

	public Clan require(String id) {
		Clan clan = of(id);
		if (clan == null) throw new Refused("You are not in a clan.");
		return clan;
	}

	public Clan requireLeader(String id) {
		Clan clan = require(id);
		if (!clan.isLeader(id)) throw new Refused("Only the clan leader can do that.");
		return clan;
	}

	public Clan requireOfficer(String id) {
		Clan clan = require(id);
		if (!clan.isOfficer(id)) throw new Refused("Only the leader and officers can do that.");
		return clan;
	}

	private void checkFree(String name, Clan own) {
		Clan taken = find(name);
		if (taken != null && taken != own) throw new Refused("The name " + visible(name) + " is already taken.");
	}

	private static void join(Clan clan, String id, String name, int rank, String addedBy, long now) {
		Member member = new Member();
		member.name = name;
		member.rank = rank;
		member.addedBy = addedBy;
		member.joined = member.lastSeen = now;
		clan.members.put(id, member);
	}

	public Clan create(String id, String player, String raw, long now) {
		if (of(id) != null) throw new Refused("Leave your clan first.");
		String name = checkName(raw, 15, "A clan name");
		checkFree(name, null);
		Clan clan = new Clan();
		clan.name = name;
		clan.createdBy = player;
		clan.created = now;
		clan.ranks.add(new Rank(0, "Leader"));
		clan.ranks.add(new Rank(1, "Officer"));
		clan.ranks.add(new Rank(2, "Member"));
		join(clan, id, player, 0, player, now);
		clans.add(clan);
		clans.forEach(c -> c.requests.remove(id));
		return clan;
	}

	public void rename(Clan clan, String raw) {
		String name = checkName(raw, 15, "A clan name");
		checkFree(name, clan);
		clan.name = name;
	}

	/** Any characters are fine here; only the visible length is limited. An empty text removes it. */
	public void describe(Clan clan, String raw) {
		String text = raw.trim().replace('§', '&');
		if (visible(text).length() > MAX_DESCRIPTION) throw new Refused("A description can be " + MAX_DESCRIPTION + " characters at most.");
		clan.description = text.isEmpty() ? null : text;
	}

	public Clan request(String by, String target, String targetName) {
		Clan clan = requireOfficer(by);
		if (of(target) != null) throw new Refused(targetName + " is already in a clan.");
		if (clan.members.size() >= MAX_MEMBERS) throw new Refused("Your clan is full.");
		if (clan.requests.putIfAbsent(target, targetName) != null) throw new Refused(targetName + " already has a request from your clan.");
		return clan;
	}

	public Clan accept(String id, String player, String clanName, long now) {
		Clan clan = find(clanName);
		if (clan == null || !clan.requests.containsKey(id)) throw new Refused("You have no request from " + clanName + ".");
		if (of(id) != null) throw new Refused("Leave your clan first.");
		if (clan.members.size() >= MAX_MEMBERS) throw new Refused("That clan is full.");
		join(clan, id, player, clan.ranks.getLast().id, clan.requests.get(id), now);
		clans.forEach(c -> c.requests.remove(id));
		return clan;
	}

	/** Removes a member. If the leader left, the longest serving officer (else member) takes over. */
	public String remove(Clan clan, String id) {
		boolean led = clan.isLeader(id);
		clan.members.remove(id);
		if (clan.members.isEmpty()) {
			clans.remove(clan);
			return null;
		}
		if (!led) return null;
		Member next = clan.members.values().stream()
				.min(Comparator.<Member, Boolean>comparing(m -> clan.level(m) == clan.ranks.size() - 1).thenComparingLong(m -> m.joined))
				.orElseThrow();
		next.rank = clan.ranks.getFirst().id;
		return next.name;
	}

	public String kick(String by, String targetName) {
		Clan clan = requireOfficer(by);
		String target = clan.memberId(targetName);
		if (target.equals(by)) throw new Refused("Use /clan leave instead.");
		if (!clan.isLeader(by) && clan.isOfficer(target)) throw new Refused("Officers can only kick members.");
		remove(clan, target);
		return target;
	}

	/** step is -1 to move up, 1 to move down, unless a rank is named. */
	public String changeRank(String by, String targetName, String rankName, int step) {
		Clan clan = requireLeader(by);
		String target = clan.memberId(targetName);
		if (target.equals(by)) throw new Refused("Use /clan transfer to hand over leadership.");
		Member member = clan.members.get(target);
		int from = clan.level(member);
		int to = rankName == null ? from + step : clan.ranks.indexOf(clan.rank(rankName));
		if (to == 0) throw new Refused(rankName == null ? member.name + " is already at the top. Use /clan transfer to make them leader."
				: "Use /clan transfer to hand over leadership.");
		if (to >= clan.ranks.size()) throw new Refused(member.name + " is already at the lowest rank.");
		if (step < 0 ? to >= from : to <= from) throw new Refused("That rank is not " + (step < 0 ? "above" : "below") + " their current one.");
		member.rank = clan.ranks.get(to).id;
		return target;
	}

	public String transfer(String by, String targetName) {
		Clan clan = requireLeader(by);
		String target = clan.memberId(targetName);
		if (target.equals(by)) throw new Refused("You are already the leader.");
		// the old leader takes the highest officer rank, or member if the clan has none
		clan.members.get(by).rank = clan.ranks.get(1).id;
		clan.members.get(target).rank = clan.ranks.getFirst().id;
		return target;
	}

	private static void checkRankFree(Clan clan, String name, Rank own) {
		for (Rank rank : clan.ranks) {
			if (rank != own && visible(rank.name).equalsIgnoreCase(visible(name))) throw new Refused("Your clan already has that rank name.");
		}
	}

	public void addRank(Clan clan, String raw) {
		String name = checkName(raw, 12, "A rank name");
		checkRankFree(clan, name, null);
		clan.ranks.add(1, new Rank(clan.nextRankId++, name));
	}

	private static int officerRank(Clan clan, String rankName) {
		int at = clan.ranks.indexOf(clan.rank(rankName));
		if (at == 0 || at == clan.ranks.size() - 1) throw new Refused("The leader and member ranks can only be renamed.");
		return at;
	}

	public void removeRank(Clan clan, String rankName) {
		int at = officerRank(clan, rankName);
		Rank gone = clan.ranks.remove(at);
		for (Member member : clan.members.values()) if (member.rank == gone.id) member.rank = clan.ranks.get(at).id;
	}

	public void moveRank(Clan clan, String rankName, String direction) {
		int at = officerRank(clan, rankName);
		boolean up = direction.toLowerCase(Locale.ROOT).equals("up");
		if (!up && !direction.equalsIgnoreCase("down")) throw new Refused("Use up or down.");
		int to = at + (up ? -1 : 1);
		if (to == 0 || to == clan.ranks.size() - 1) throw new Refused("That rank cannot move further " + (up ? "up." : "down."));
		clan.ranks.add(to, clan.ranks.remove(at));
	}

	public void renameRank(Clan clan, String rankName, String raw) {
		Rank rank = clan.rank(rankName);
		String name = checkName(raw, 12, "A rank name");
		checkRankFree(clan, name, rank);
		rank.name = name;
	}
}
