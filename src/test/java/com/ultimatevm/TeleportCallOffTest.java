package com.ultimatevm;

import java.util.Collections;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * A teleport is only told while the mine is still likely to blow up before 5:00: once a fix (yours,
 * a teammate's), a check or an earthquake makes it safe, or it's 5:00, it's called off.
 */
public class TeleportCallOffTest
{
	private static final int STABILITY = 30;
	private static final int START = 200;

	/** A set of vents that blows the mine up before 5:00 with no fix, and not once one chamber flips. */
	private static final class Danger
	{
		final List<int[]> candidates;
		final int safeChamber;
		final int stability;

		Danger(int[] vents, int safeChamber, int stability)
		{
			this.candidates = Collections.singletonList(vents);
			this.safeChamber = safeChamber;
			this.stability = stability;
		}

		StrategyPredictor predictor(StrategyCoach.Observation o)
		{
			return new StrategyPredictor(candidates, new double[]{1}, o.chamberStatus, o.stability, o.startSecond);
		}
	}

	private static Danger danger()
	{
		return danger(STABILITY, 0);
	}

	/** The n-th such set of vents (0 = the first) at this stability, or null. */
	private static Danger danger(int stability, int n)
	{
		for (int a = 0; a <= 100; a += 5)
		{
			for (int b = 0; b <= 100; b += 5)
			{
				for (int c = 0; c <= 100; c += 5)
				{
					List<int[]> v = Collections.singletonList(new int[]{a, b, c});
					if (Simulator.blowUpTimes(v, 0, stability, START, 300, null)[0] > 300)
					{
						continue;
					}
					for (int flip = 1; flip <= 4; flip <<= 1)
					{
						if (Simulator.blowUpTimes(v, flip, stability, START, 300, null)[0] > 300 && n-- == 0)
						{
							return new Danger(new int[]{a, b, c}, flip, stability);
						}
					}
				}
			}
		}
		if (stability == STABILITY)
		{
			throw new AssertionError("no vents found that a single fix makes safe");
		}
		return null;
	}

	private static StrategyCoach.Observation observe(double now, int chamber, int boulder, boolean update)
	{
		return observe(now, chamber, boulder, update, STABILITY);
	}

	private static StrategyCoach.Observation observe(double now, int chamber, int boulder, boolean update, int stability)
	{
		StrategyCoach.Observation o = new StrategyCoach.Observation();
		o.now = now;
		o.startSecond = (int) Math.floor(now) + 1;
		o.stability = stability;
		o.chamberStatus = chamber;
		o.boulderNumber = boulder;
		o.atBoulder = true;
		o.playerCount = 2;
		o.stabilityUpdate = update;
		return o;
	}

	/** Solo: at B3 with the mine about to blow up, then safe (and the teleport called off). */
	private static StrategyCoach soloAtB3(Danger d)
	{
		// Safe until B3 (no predictor: nothing decided), then the danger.
		StrategyCoach coach = new StrategyCoach(o -> o.stability >= 100 ? null : d.predictor(o));
		StrategyCoach.Observation early = observe(150, 0, 2, false);
		early.stability = 100;
		coach.update(early);
		coach.onBoulderBroken(1, early);
		coach.onBoulderBroken(2, early);
		coach.update(early);
		assertEquals(CoachAction.TELEPORT, coach.update(observe(START, 0, 3, false)).action);
		return coach;
	}

	@Test
	public void soloTeleportIsCalledOffOnceAFixMakesTheMineSafe()
	{
		Danger d = danger();
		StrategyCoach coach = soloAtB3(d);
		StrategyCoach.Instruction i = coach.update(observe(START + 1, d.safeChamber, 3, false));
		assertNotEquals(CoachAction.TELEPORT, i.action);
		assertTrue(String.join(" / ", coach.takeLog()).contains("Teleport called off"));
	}

	@Test
	public void soloTeleportStandsWhileTheMineIsStillInDanger()
	{
		Danger d = danger();
		StrategyCoach coach = soloAtB3(d);
		for (int t = START + 1; t < START + 30; t++)
		{
			assertEquals(CoachAction.TELEPORT, coach.update(observe(t, 0, 3, t % 15 == 0)).action);
		}
	}

	@Test
	public void soloTeleportIsNotToldAfterFiveMinutes()
	{
		Danger d = danger();
		StrategyCoach coach = soloAtB3(d);
		assertNotEquals(CoachAction.TELEPORT, coach.update(observe(301, 0, 3, false)).action);
	}

	@Test
	public void duoTeleportIsCalledOffOnceAFixMakesTheMineSafe()
	{
		// A blow-up too soon for any fix trip: the duo coach teleports.
		for (int stability = 3; stability <= 25; stability++)
		{
			for (int n = 0; n < 6; n++)
			{
				Danger d = danger(stability, n);
				if (d == null)
				{
					break;
				}
				DuoCoach coach = new DuoCoach(true, d::predictor);
				double now = START;
				StrategyCoach.Instruction i = null;
				for (int k = 0; k < 40 && (i == null || i.action != CoachAction.TELEPORT); k++, now += 0.6)
				{
					i = coach.update(observe(now, 0, 1, k == 0, d.stability));
				}
				if (i.action != CoachAction.TELEPORT)
				{
					continue;
				}
				// The chamber is flipped (by either player): safe, so the teleport is called off.
				coach.takeLog();
				i = coach.update(observe(now, d.safeChamber, 1, false, d.stability));
				assertNotEquals(CoachAction.TELEPORT, i.action);
				assertTrue(String.join(" / ", coach.takeLog()).contains("teleport called off"));
				return;
			}
		}
		throw new AssertionError("no game found where the duo coach teleports");
	}
}
