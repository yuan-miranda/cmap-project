package net.yuanmiranda.trial;

import java.util.Map;
import java.util.UUID;

/** When each player last got a reward from a vault, in real time. */
public interface RewardTimes {
	Map<UUID, Long> rewardTimes();
}
