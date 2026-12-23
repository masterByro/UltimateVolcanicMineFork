package com.ultimatevm;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.Test;

/**
 * The shortcuts that make the coach's simulations cheaper (only the move/update seconds visited,
 * the no-fix stretch shared between plans, the likely set sorted as primitives) give exactly the
 * answers of the plain second-by-second versions they replace.
 */
public class SimulationShortcutsTest
{
	/** The plain run: every second from the start, flips landing before their second's events. */
	private static int reference(int a, int b, int c, int chamberStatus, int stability, int time, int endTime,
		List<Simulator.FlipEvent> flipEvents, boolean finalStability)
	{
		List<Simulator.FlipEvent> flips = new ArrayList<>(flipEvents);
		flips.sort((x, y) -> Integer.compare(x.time, y.time));
		int startTime = Math.max(0, Math.min(555, time));
		int s = Math.max(0, Math.min(100, stability));
		if (s <= 0 && startTime % 15 != 0)
		{
			return finalStability ? -1 : startTime;
		}
		int chamber = chamberStatus;
		int next = 0;
		while (next < flips.size() && flips.get(next).time < startTime)
		{
			chamber ^= flips.get(next++).chamberBit;
		}
		for (int t = startTime; t <= endTime; t++)
		{
			while (next < flips.size() && flips.get(next).time == t)
			{
				chamber ^= flips.get(next++).chamberBit;
			}
			if (t > 0 && t % 6 == 0 && t != 300)
			{
				int[] v = VentRules.move(a, b, c, chamber);
				a = v[0];
				b = v[1];
				c = v[2];
			}
			if (t > 0 && t % 15 == 0)
			{
				s = Math.max(0, Math.min(100, s + VentRules.stabilityChange(a, b, c)));
				if (s <= 0)
				{
					return finalStability ? -1 : t;
				}
			}
		}
		return finalStability ? s : Simulator.NEVER;
	}

	private static List<int[]> randomCandidates(Random random, int n)
	{
		List<int[]> out = new ArrayList<>();
		for (int i = 0; i < n; i++)
		{
			out.add(new int[]{random.nextInt(101), random.nextInt(101), random.nextInt(101)});
		}
		return out;
	}

	private static List<Simulator.FlipEvent> randomFlips(Random random, int from, int to)
	{
		List<Simulator.FlipEvent> flips = new ArrayList<>();
		int n = random.nextInt(4);
		for (int i = 0; i < n; i++)
		{
			flips.add(new Simulator.FlipEvent(from + random.nextInt(Math.max(1, to - from)), 1 << random.nextInt(3)));
		}
		return flips;
	}

	@Test
	public void onlyTheMoveAndUpdateSecondsAreNeeded()
	{
		Random random = new Random(7);
		for (int round = 0; round < 400; round++)
		{
			List<int[]> candidates = randomCandidates(random, 30);
			int chamber = random.nextInt(8);
			int stability = random.nextInt(101);
			int time = random.nextInt(560);
			int end = time + random.nextInt(320);
			// Flips before the start, at it, between events and on them.
			List<Simulator.FlipEvent> flips = randomFlips(random, Math.max(0, time - 20), end + 5);
			int[] times = Simulator.blowUpTimes(candidates, chamber, stability, time, end, flips);
			int[] finals = Simulator.finalStabilities(candidates, chamber, stability, time, end, flips);
			for (int i = 0; i < candidates.size(); i++)
			{
				int[] v = candidates.get(i);
				assertEquals(reference(v[0], v[1], v[2], chamber, stability, time, end, flips, false), times[i]);
				assertEquals(reference(v[0], v[1], v[2], chamber, stability, time, end, flips, true), finals[i]);
			}
		}
	}

	@Test
	public void plansSharingTheNoFixStretchGetTheSameAnswers()
	{
		Random random = new Random(11);
		for (int round = 0; round < 60; round++)
		{
			List<int[]> candidates = randomCandidates(random, 200);
			double[] weights = new double[candidates.size()];
			for (int i = 0; i < weights.length; i++)
			{
				weights[i] = random.nextDouble();
			}
			int chamber = random.nextInt(8);
			int stability = 1 + random.nextInt(100);
			int time = random.nextInt(280);
			StrategyPredictor shared = new StrategyPredictor(candidates, weights, chamber, stability, time);
			// Many plans on one predictor (snapshots reused in any order), each checked against a fresh one.
			for (int plan = 0; plan < 12; plan++)
			{
				List<Simulator.FlipEvent> flips = random.nextInt(4) == 0 ? Collections.emptyList()
					: randomFlips(random, time, 300);
				int end = time + random.nextInt(300 - time + 1);
				int[] direct = Simulator.blowUpTimes(candidates, chamber, stability, time, end, flips);
				double dead = 0;
				double total = 0;
				for (int i = 0; i < direct.length; i++)
				{
					total += weights[i];
					dead += direct[i] <= end ? weights[i] : 0;
				}
				assertEquals(dead / total, shared.deathRate(flips, end), 1e-12);
				StrategyPredictor fresh = new StrategyPredictor(candidates, weights, chamber, stability, time);
				assertArrayEquals(fresh.cumulativeDeathByUpdate(flips, end), shared.cumulativeDeathByUpdate(flips, end), 1e-12);
				assertEquals(fresh.deathTime(end, 0.1, flips), shared.deathTime(end, 0.1, flips));
			}
		}
	}

	@Test
	public void theLikelySetOrderIsAStableSortByWeight()
	{
		Random random = new Random(3);
		for (int round = 0; round < 50; round++)
		{
			int n = 1 + random.nextInt(3000);
			double[] weights = new double[n + 5];
			for (int i = 0; i < weights.length; i++)
			{
				// Few distinct values, so there are many ties (as at the start of a game).
				weights[i] = random.nextInt(round % 2 == 0 ? 4 : 1000) / 7.0;
			}
			Integer[] boxed = new Integer[n];
			for (int i = 0; i < n; i++)
			{
				boxed[i] = i;
			}
			java.util.Arrays.sort(boxed, (x, y) -> Double.compare(weights[y], weights[x]));
			int[] expected = new int[n];
			for (int i = 0; i < n; i++)
			{
				expected[i] = boxed[i];
			}
			assertArrayEquals(expected, VentInference.mostLikelyFirst(weights, n));
		}
	}
}
