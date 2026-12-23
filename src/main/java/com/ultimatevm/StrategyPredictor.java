package com.ultimatevm;

import java.util.Collections;
import java.util.List;

/**
 * What the strategy asks of the vent inference, as in the simulator's VentTracker: the weighted
 * share of the still-possible vents that blow the mine up by a time (no earthquakes, optionally with
 * planned chamber fixes), the earliest such time, and how likely a vent is heading away from 50.
 */
final class StrategyPredictor
{
	private final List<int[]> candidates;
	private final double[] weights;
	private final double totalWeight;
	final int chamberStatus;
	final int stability;
	/** First simulation second still to come. */
	final int time;

	StrategyPredictor(List<int[]> candidates, double[] weights, int chamberStatus, int stability, int time)
	{
		this.candidates = candidates;
		this.weights = weights;
		double total = 0;
		for (double w : weights)
		{
			total += w;
		}
		this.totalWeight = total;
		this.chamberStatus = chamberStatus;
		this.stability = stability;
		this.time = time;
	}

	/** Snapshots of the no-fix stretch already simulated, by second (a few kept). */
	private final java.util.TreeMap<Integer, Simulator.Snapshot> snapshots = new java.util.TreeMap<>();
	private static final int MAX_SNAPSHOTS = 4;

	/**
	 * Each candidate's blow-up second (as {@link Simulator#blowUpTimes}). Until the first flip every
	 * plan plays out the same, so that stretch comes from a snapshot shared by the calls on this
	 * predictor (the coach tries many plans on one), and only the rest is simulated per call.
	 */
	private int[] blowUpTimes(int endTime, List<Simulator.FlipEvent> flips)
	{
		int firstFlip = Integer.MAX_VALUE;
		if (flips != null)
		{
			for (Simulator.FlipEvent flip : flips)
			{
				firstFlip = Math.min(firstFlip, flip.time);
			}
		}
		int until = (int) Math.min(firstFlip, (long) endTime + 1);
		Simulator.Snapshot start = until > time ? snapshotAt(until) : null;
		if (start == null)
		{
			return Simulator.blowUpTimes(candidates, chamberStatus, stability, time, endTime, flips);
		}
		return Simulator.blowUpTimesFrom(start, chamberStatus, endTime, flips);
	}

	/** The candidates with the events before {@code until} done (no flips), from the nearest snapshot. */
	private synchronized Simulator.Snapshot snapshotAt(int until)
	{
		Simulator.Snapshot cached = snapshots.get(until);
		if (cached != null)
		{
			return cached;
		}
		java.util.Map.Entry<Integer, Simulator.Snapshot> before = snapshots.floorEntry(until);
		Simulator.Snapshot from = before != null ? before.getValue() : Simulator.snapshot(candidates, stability, time);
		if (from.time >= until)
		{
			// The start is already past it (time clamped): nothing to share.
			return null;
		}
		Simulator.Snapshot at = Simulator.advance(from, chamberStatus, until);
		snapshots.put(until, at);
		while (snapshots.size() > MAX_SNAPSHOTS)
		{
			snapshots.pollFirstEntry();
		}
		return at;
	}

	boolean isEmpty()
	{
		return candidates.isEmpty() || totalWeight <= 0;
	}

	int size()
	{
		return candidates.size();
	}

	/** Weighted share (0-1) blowing up by endTime with these fixes. */
	double deathRate(List<Simulator.FlipEvent> flips, int endTime)
	{
		if (isEmpty() || endTime < time)
		{
			return 0;
		}
		int[] times = blowUpTimes(endTime, flips);
		double dead = 0;
		for (int i = 0; i < times.length; i++)
		{
			if (times[i] <= endTime)
			{
				dead += weights[i];
			}
		}
		return dead / totalWeight;
	}

	double deathRate(int endTime)
	{
		return deathRate(Collections.emptyList(), endTime);
	}

	/**
	 * Cumulative blow-up share at each stability update from now to endTime (index i = the i-th
	 * update second from {@link #firstUpdateAtOrAfter}), with these fixes.
	 */
	double[] cumulativeDeathByUpdate(List<Simulator.FlipEvent> flips, int endTime)
	{
		int first = firstUpdateAtOrAfter(time);
		int n = first > endTime ? 0 : (endTime - first) / 15 + 1;
		double[] out = new double[n];
		if (isEmpty() || n == 0)
		{
			return out;
		}
		int[] times = blowUpTimes(endTime, flips);
		for (int i = 0; i < times.length; i++)
		{
			if (times[i] <= endTime)
			{
				int index = Math.max(0, (times[i] - first + 14) / 15);
				if (index < n)
				{
					out[index] += weights[i] / totalWeight;
				}
			}
		}
		for (int i = 1; i < n; i++)
		{
			out[i] += out[i - 1];
		}
		return out;
	}

	static int firstUpdateAtOrAfter(int t)
	{
		return Math.max(15, (t + 14) / 15 * 15);
	}

	/**
	 * The first update second by which more than {@code risk} of the weight has blown up (no more
	 * fixes), or null. risk 0 = the earliest blow-up of any still-possible set of vents.
	 */
	Integer deathTime(int endTime, double risk)
	{
		return deathTime(endTime, risk, Collections.emptyList());
	}

	/** As {@link #deathTime(int, double)}, with these chamber flips. */
	Integer deathTime(int endTime, double risk, List<Simulator.FlipEvent> flips)
	{
		if (isEmpty())
		{
			return null;
		}
		int[] times = blowUpTimes(endTime, flips);
		int first = firstUpdateAtOrAfter(time);
		for (int t = first; t <= endTime; t += 15)
		{
			double dead = 0;
			for (int i = 0; i < times.length; i++)
			{
				if (times[i] <= t)
				{
					dead += weights[i];
				}
			}
			if (dead > risk * totalWeight + 1e-12)
			{
				return t;
			}
		}
		return null;
	}

	/**
	 * Expected value of riskByStability[stability at endTime] over the candidates (with these fixes);
	 * a candidate blowing up before then counts 1. The duo coach's price on the 5:00 stability.
	 */
	double expectedByFinalStability(List<Simulator.FlipEvent> flips, int endTime, double[] riskByStability)
	{
		if (isEmpty())
		{
			return 0;
		}
		int[] finals = Simulator.finalStabilities(candidates, chamberStatus, stability, time, endTime, flips);
		double sum = 0;
		for (int i = 0; i < finals.length; i++)
		{
			sum += weights[i] * (finals[i] < 0 ? 1.0 : riskByStability[Math.min(100, finals[i])]);
		}
		return sum / totalWeight;
	}

	/** The vent's value as the simulator's tracker works in it (blocked: 100 - v), if every candidate agrees. */
	Integer knownEffectiveValue(int vent)
	{
		if (!isKnown(vent))
		{
			return null;
		}
		int v = candidates.get(0)[vent];
		return (chamberStatus & (1 << vent)) != 0 ? 100 - v : v;
	}

	/**
	 * The chance vent (0 = A) is heading away from 50: below 50 and falling (chamber open) or above
	 * 50 and rising (chamber blocked) - the simulator's "effective value below 50".
	 */
	double pHeadingAway(int vent)
	{
		if (isEmpty())
		{
			return 0;
		}
		boolean blocked = (chamberStatus & (1 << vent)) != 0;
		double away = 0;
		for (int i = 0; i < candidates.size(); i++)
		{
			int v = candidates.get(i)[vent];
			int effective = blocked ? 100 - v : v;
			if (effective < 50)
			{
				away += weights[i];
			}
		}
		return away / totalWeight;
	}

	/** True when every still-possible set of vents agrees on this vent's value. */
	boolean isKnown(int vent)
	{
		if (candidates.isEmpty())
		{
			return false;
		}
		int value = candidates.get(0)[vent];
		for (int[] v : candidates)
		{
			if (v[vent] != value)
			{
				return false;
			}
		}
		return true;
	}
}
