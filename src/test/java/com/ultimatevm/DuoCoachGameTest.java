package com.ultimatevm;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Whole duo games: two players, each following their own coach (West and East), on the real vent
 * rules with random earthquakes and the plugin's vent inference. Each step takes the simulator's
 * walk to it (and the time to block or unblock), a boulder takes both players' mining. Checks neither coach gets stuck, nobody is told to block a
 * chamber without a rock, and the games end well.
 */
public class DuoCoachGameTest
{
	private static final int U = VentRules.UNKNOWN;
	private static final double DAMAGE_PER_TICK = 41 / 71.01 * 0.6;
	private static final int[] ROLL_TICKS = {13, 18, 26, 32};

	static final class Outcome
	{
		boolean died;
		boolean teleported;
		int skippedFixes;
		int boulders;
		final int[] caps = new int[2];
		final int[] checks = new int[2];
		final List<String> problems = new ArrayList<>();
		final List<String> steps = new ArrayList<>();
	}

	/** One simulated player following its coach. */
	private static final class Sim
	{
		final DuoCoach coach;
		final String name;
		String stepKey;
		int walk;
		String node;
		int rocks;
		int caps;
		final int[] rocksTaken = new int[3];
		boolean out;
		int sameStepTicks;

		Sim(DuoCoach coach, String name)
		{
			this.coach = coach;
			this.name = name;
		}
	}

	static Outcome play(long seed)
	{
		return play(seed, false);
	}

	/** westSkipsFixes: West never goes to fix a chamber (keeps mining), as a player may. */
	static Outcome play(long seed, boolean westSkipsFixes)
	{
		Random random = new Random(seed);
		int a = 30 + random.nextInt(41), b = 30 + random.nextInt(41), c = 30 + random.nextInt(41);
		int stability = 50;
		int chamber = 0;
		boolean[] checked = new boolean[3];
		int[] rockBackAt = new int[3];      // rem when each pile has a rock again (0 = there)
		VentInference inference = new VentInference();
		StrategyCoach.PredictorSource predictors = o ->
		{
			int n = inference.getCount();
			return n == 0 || n > (o.now < 300 ? 10000 : 200000) ? null
				: new StrategyPredictor(inference.getCandidates(), inference.getWeights(), o.chamberStatus, o.stability, o.startSecond);
		};
		Sim west = new Sim(new DuoCoach(true, predictors), "West");
		Sim east = new Sim(new DuoCoach(false, predictors), "East");
		west.node = "W";
		east.node = "E";
		Sim[] sims = {east, west};
		Outcome out = new Outcome();
		int boulder = 1;
		double health = 41 * 2;
		int boulderReadyAt = 1000 - 20;
		for (int rem = 1000; rem >= 0; rem--)
		{
			boolean quake = rem % 15 == 0 && rem < 1000 && random.nextDouble() < 16.0 / 89;
			if (rem < 1000 && rem % 10 == 0 && rem != 500 && !(rem % 30 == 0 && quake))
			{
				int[] v = VentRules.move(a, b, c, chamber);
				a = v[0];
				b = v[1];
				c = v[2];
			}
			if (rem < 1000 && rem % 25 == 0 && rem > 50 && !(rem % 75 == 0 && quake))
			{
				stability = VentRules.clampStability(stability + VentRules.stabilityChange(a, b, c));
				if (stability <= 0 && rem > 75)
				{
					out.died = true;
					out.problems.add("died at rem " + rem);
					return out;
				}
			}
			if (rem == 500)
			{
				a = random.nextInt(101);
				b = random.nextInt(101);
				c = random.nextInt(101);
				checked = new boolean[3];
			}
			int[] raw = {checked[0] ? a : U, checked[1] ? b : U, checked[2] ? c : U};
			inference.onTick(rem, stability, raw, chamber, 2);
			if (quake)
			{
				inference.takeEarthquakeEffect();
			}
			int miners = 0;
			for (Sim s : sims)
			{
				if (s.out)
				{
					continue;
				}
				StrategyCoach.Observation o = new StrategyCoach.Observation();
				o.now = (1000 - rem) * 0.6;
				o.startSecond = (1000 - Math.max(0, rem)) * 3 / 5 + 1;
				o.stability = stability;
				o.chamberStatus = chamber;
				o.rawVents = raw;
				o.boulderNumber = boulder;
				o.rocksInHand = s.rocks;
				o.capsMade = s.caps;
				o.playerCount = 2;
				o.stabilityUpdate = rem % 25 == 24;
				o.rocksTaken = s.rocksTaken.clone();
				o.rockAvailable = new boolean[]{rockBackAt[0] == 0 || rem <= rockBackAt[0], rockBackAt[1] == 0 || rem <= rockBackAt[1],
					rockBackAt[2] == 0 || rem <= rockBackAt[2]};
				StrategyCoach.Instruction i = s.coach.update(o);
				String key = i.action + ":" + i.spot + ":" + i.text;
				if (!key.equals(s.stepKey))
				{
					s.stepKey = key;
					// The walk there (the simulator's legs), and how long the action takes.
					String to = node(i.place);
					double ticks = to == null || s.node == null ? 0 : DuoData.get().leg(s.node, to, Math.min(4, boulder - 1));
					if (i.action == CoachAction.CAP_CHAMBER || i.action == CoachAction.FIX_CHAMBER)
					{
						ticks += i.text.startsWith("Unblock") || (i.detail != null && i.detail.contains("unblock")) ? 3.44 : 1;
					}
					s.walk = (int) Math.ceil(ticks);
					if (to != null)
					{
						s.node = to;
					}
					s.sameStepTicks = 0;
					out.steps.add(String.format("%5.1f %s: %s%s%s", o.now, s.name, i.text, i.detail == null ? "" : " (" + i.detail + ")",
						i.next == null ? "" : "  -> " + i.next));
				}
				if (i.action != CoachAction.MINE_BOULDER && ++s.sameStepTicks > 200)
				{
					out.problems.add(s.name + " stuck on " + i.text + " at " + o.now);
					return out;
				}
				if (s.walk > 0)
				{
					s.walk--;
					continue;
				}
				if (westSkipsFixes && s == west && i.action == CoachAction.FIX_CHAMBER)
				{
					out.skippedFixes++;
					miners += boulder <= 5 && rem <= boulderReadyAt ? 1 : 0;
					continue;
				}
				switch (i.action)
				{
					case LEAVE:
					case TELEPORT:
						s.out = true;
						out.teleported |= i.action == CoachAction.TELEPORT;
						break;
					case MINE_BOULDER:
						if (boulder <= 5 && rem <= boulderReadyAt && !i.text.startsWith("Build"))
						{
							miners++;
						}
						else if (i.text.startsWith("Build") && boulder == 5 && rem <= boulderReadyAt)
						{
							miners++;
						}
						break;
					case CHECK_VENT:
					{
						int v = i.spot.name().charAt(5) - 'A';
						if (!checked[v])
						{
							checked[v] = true;
							out.checks[s == west ? 1 : 0]++;
						}
						break;
					}
					case FIX_CHAMBER:
					case CAP_CHAMBER:
					{
						int v = i.spot == MineLayout.Spot.CHAMBER_A ? 0 : i.spot == MineLayout.Spot.CHAMBER_B ? 1 : 2;
						boolean blocking = (chamber & (1 << v)) == 0;
						boolean wanted = i.text.startsWith("Cap") || (i.action == CoachAction.CAP_CHAMBER ? !i.text.startsWith("Unblock") == blocking
							: (i.detail != null && i.detail.contains("unblock")) != blocking);
						if (!wanted)
						{
							break; // already as the step wants it (a partner did it)
						}
						if (blocking && s.rocks == 0)
						{
							if (rockBackAt[v] == 0 || rem <= rockBackAt[v])
							{
								// A fix blocks with the chamber's own pile right there.
								rockBackAt[v] = rem - 25;
							}
							else if (i.action == CoachAction.CAP_CHAMBER)
							{
								out.problems.add(s.name + " told to block " + v + " without a rock at " + o.now);
								break;
							}
						}
						else if (blocking)
						{
							s.rocks--;
						}
						chamber ^= 1 << v;
						s.caps++;
						out.caps[s == west ? 1 : 0]++;
						break;
					}
					case TAKE_ROCK:
					{
						int v = i.spot == MineLayout.Spot.ROCK_A ? 0 : i.spot == MineLayout.Spot.ROCK_B ? 1 : 2;
						if (rockBackAt[v] == 0 || rem <= rockBackAt[v])
						{
							rockBackAt[v] = rem - 25;
							s.rocks++;
							s.rocksTaken[v]++;
						}
						break;
					}
					default:
						break;
				}
			}
			if (west.out && east.out)
			{
				out.boulders = boulder - 1 + (boulder > 5 ? 0 : 0);
				return out;
			}
			if (boulder <= 5 && rem <= boulderReadyAt && miners > 0)
			{
				health -= miners * DAMAGE_PER_TICK;
				if (health <= 0)
				{
					for (Sim s : sims)
					{
						s.coach.onBoulderBroken(boulder, null);
					}
					out.steps.add(String.format("%5.1f boulder %d breaks", (1000 - rem) * 0.6, boulder));
					if (boulder < 5)
					{
						boulderReadyAt = rem - ROLL_TICKS[boulder - 1];
						health = (boulder + 1 == 5 ? 61 : 41) * 2;
					}
					boulder++;
					out.boulders = boulder - 1;
				}
			}
		}
		out.problems.add("game ran out without leaving");
		return out;
	}

	/** The engine node of a route place (DuoCoach.place, the other way). */
	private static String node(String place)
	{
		if (place == null)
		{
			return null;
		}
		switch (place)
		{
			case "start": return "W";
			case "E stair": return "E";
			case "W stair": return "W";
			case "B3w": return "B3";
			case "B2w": return "B2";
			default:
				if (place.endsWith(" chamber"))
				{
					return place.charAt(0) + "ch";
				}
				if (place.endsWith(" rock"))
				{
					return place.charAt(0) + "r";
				}
				if (place.contains(" vent"))
				{
					return place.charAt(0) + "v" + (place.endsWith(" N") ? "N" : "");
				}
				return place;
		}
	}

	/** A fix you don't go to is dropped after a while (the coach doesn't wait on it for good). */
	@Test
	public void aSkippedFixIsDropped()
	{
		int skipped = 0;
		List<String> stuck = new ArrayList<>();
		for (long seed = 1; seed <= 20; seed++)
		{
			Outcome o = play(seed, true);
			skipped += o.skippedFixes > 0 ? 1 : 0;
			for (String p : o.problems)
			{
				if (p.contains("stuck"))
				{
					stuck.add("seed " + seed + ": " + p);
				}
			}
		}
		System.out.println("Games with a skipped fix: " + skipped + ", stuck: " + stuck);
		assertTrue("some games have a fix to skip", skipped > 0);
		assertTrue("stuck: " + stuck, stuck.isEmpty());
	}

	@Test
	public void duoGamesRunToTheEnd()
	{
		int games = Integer.getInteger("coachGames", 20);
		int died = 0;
		int finished = 0;
		int teleported = 0;
		List<String> problems = new ArrayList<>();
		Outcome first = null;
		for (long seed = 1; seed <= games; seed++)
		{
			Outcome o = play(seed);
			if (first == null)
			{
				first = o;
			}
			died += o.died ? 1 : 0;
			teleported += o.teleported ? 1 : 0;
			finished += o.boulders >= 5 ? 1 : 0;
			for (String p : o.problems)
			{
				if (!p.startsWith("died"))
				{
					problems.add("seed " + seed + ": " + p);
				}
			}
			if (!o.problems.isEmpty() && problems.size() <= 3)
			{
				System.out.println("Seed " + seed + ":");
				for (String s : o.steps)
				{
					System.out.println("  " + s);
				}
			}
		}
		System.out.println("Duo coach games: " + games + ", B5 finished " + finished + ", teleported " + teleported + ", died " + died);
		if (first != null)
		{
			System.out.println("First game:");
			for (String s : first.steps)
			{
				System.out.println("  " + s);
			}
		}
		for (String p : problems)
		{
			System.out.println("  " + p);
		}
		assertTrue("problems: " + problems, problems.isEmpty());
		assertEquals("deaths", 0, died);
		assertTrue("most games finish B5", finished >= games * 0.6);
	}
}
