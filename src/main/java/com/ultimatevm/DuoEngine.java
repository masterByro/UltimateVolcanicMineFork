package com.ultimatevm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The simulator's duo strategy (volcanicMine duoStrategy.DuoGame with the default Strategy), ported
 * so the coach can guide either role. Both players are modelled: each has a list of steps (walk,
 * check, fix, cap, take a rock, mine, leave), and the same decisions as the simulator add to them -
 * fix trips at each stability update, cap pairs while B4 is mined, the east player's C/B check run
 * around 5:00, the B5 roll-in (one caps, one builds), the end caps, and when to leave.
 *
 * <p>Roles: player 0 is East (down the East stairs, mines B1-B3 from the east, does the C/B check
 * run), player 1 is West (the runner: from the West stairs via the A chamber's rock to check A,
 * fixing it there if it's heading away, then the B vent, and mines B1-B3 from the west).
 *
 * <p>The engine doesn't move time or the mine itself: a {@link World} supplies the vents, stability
 * and chambers and carries out (or, in the game, confirms) each check, flip and rock; the driver
 * calls {@link #step}, {@link #onUpdate}, {@link #boulderBroke} and {@link #reset} as time passes.
 */
final class DuoEngine
{
	static final double TICK = 0.6;
	static final double GAME_END = 600.0;
	static final int RESET_TIME = 300;
	static final int LAST_UPDATE = 555;
	static final int CAP_CUTOFF = 570;
	static final int MAX_PAID_CAPS = 6;
	static final int[] ROLL_TICKS = {13, 18, 26, 32};
	// B4 -> B5 with a partner building: builder ticks, capper chamber -> B5 over the platforms,
	// and the soonest after B4 breaks the capper can be there.
	static final double ROLL_BUILDER = 26.0;
	static final double ROLL_CAPPER = 15.0;
	static final double ROLL_EARLIEST = 25.0;
	static final String[] BOULDER_NODES = {"B1", "B2", "B3", "B4", "B5"};
	static final int ROCK_RESPAWN = 25;
	static final int ROCK_TAKE = 1;
	static final double BLOCK = 1.0;
	static final double UNBLOCK = 3.44;
	static final int CLIMB = 3;
	static final int LOBBY_EXIT = 20;
	static final int TELEPORT_TICKS = 4;

	// The default Strategy's switches.
	static final double DEATH_SECONDS = 1000.0;
	static final double EXIT_RISK = 0.1;
	static final double TELEPORT_RISK = 0.5;
	static final double H2_SECONDS = 150.0;
	static final int H2_WINDOW = 60;
	static final double LEAVE_MARGIN = 0.6;
	static final double FIX_UNPAID_PENALTY = 5.0; // fix_unpaid_penalty
	static final double TRIP_WEIGHT = 0.9;
	static final double START_ROCK_TICKS = 4.0;
	static final int ROLL_PAIR_LEFT = 2;
	static final String H2_CHECKS = "CB";
	static final String H2_CHECKS_END = "B4";

	static final int EAST = 0;
	static final int WEST = 1;

	/** The mine, as the engine sees it and acts on it. */
	interface World
	{
		/** The still-possible vents now (first simulation second still to come: floor(t) + 1), or null. */
		StrategyPredictor predictor();

		int chambers();

		int stability();

		/** p checks the vent (0 = A): true once it's done (the vent is known). */
		boolean check(Player p, int vent);

		/** p flips the chamber so its blocked bit is target: true once done. */
		boolean flip(Player p, int vent, boolean target, String why);

		/** p takes a rock from the pile: true once done. */
		boolean takeRock(Player p, int pile);

		/** The vent's value shows (someone has checked it): a check done early. */
		default boolean known(int vent)
		{
			return false;
		}

		/** The game: an action may be done before the model expects it (walked faster). */
		default boolean early()
		{
			return false;
		}

		/** When the rock pile is next up (the model's guess; the game knows better). */
		default double rockReady(int pile, double modelGuess)
		{
			return modelGuess;
		}
	}

	/** One step of a player's plan (the simulator's step tuples). */
	static final class Step
	{
		final String kind;
		String s;          // node, vent or pile
		double t;          // "at" / "arrive_at": absolute time
		String what;       // "at": "fix" or "check"
		double n;          // "goto": ticks; "pause": seconds
		boolean target;    // flips: the chamber's blocked bit afterwards
		int baseline = -1; // the game: the count before the action (rocks taken)
		double startedAt = -1;

		Step(String kind)
		{
			this.kind = kind;
		}

		static Step of(String kind, String s)
		{
			Step st = new Step(kind);
			st.s = s;
			return st;
		}

		static Step at(double when, String what, String vent, boolean target)
		{
			Step st = of("at", vent);
			st.t = when;
			st.what = what;
			st.target = target;
			return st;
		}

		static Step arriveAt(double when, String node)
		{
			Step st = of("arrive_at", node);
			st.t = when;
			return st;
		}

		static Step pause(double seconds)
		{
			Step st = new Step("pause");
			st.n = seconds;
			return st;
		}

		Step copy()
		{
			Step c = new Step(kind);
			c.s = s;
			c.t = t;
			c.what = what;
			c.n = n;
			c.target = target;
			c.baseline = baseline;
			c.startedAt = startedAt;
			return c;
		}

		boolean is(String k)
		{
			return kind.equals(k);
		}

		@Override
		public String toString()
		{
			switch (kind)
			{
				case "at":
					return "at(" + Math.round(t * 10) / 10.0 + " " + what + " " + s + ")";
				case "arrive_at":
					return "arrive_at(" + Math.round(t * 10) / 10.0 + " " + s + ")";
				case "goto":
					return "goto(" + s + " " + n + ")";
				case "pause":
					return "pause(" + n + ")";
				default:
					return s == null ? kind : kind + "(" + s + ")";
			}
		}
	}

	/** A trip from a boulder (fix / check stops), or a cap pair (cap = true). */
	static final class Trip
	{
		boolean cap;
		double start;
		String startNode;
		String stops;
		String endNode;
		DuoData.Trip data;
	}

	static final class Player
	{
		final int pid;
		String node = "W";
		double busyUntil;
		List<Step> steps = new ArrayList<>();
		boolean mining;
		int caps;
		int rocks;
		Double outAt;
		boolean exiting;
		Double leaveAt;
		char side = 'w';
		String walkFrom;
		double walkStart;
		Trip trip;

		Player(int pid)
		{
			this.pid = pid;
		}

		boolean active()
		{
			return outAt == null && !exiting;
		}

		boolean firstStepIsMine()
		{
			return steps.size() > 0 && steps.get(0).is("mine");
		}
	}

	/** A fix on its way: when it lands, which vent. */
	static final class Act
	{
		final double t;
		final String v;

		Act(double t, String v)
		{
			this.t = t;
			this.v = v;
		}
	}

	final DuoData data;
	final World world;
	final Player[] players = {new Player(0), new Player(1)};
	final Player runner = players[WEST];
	double t;
	int boulder;
	double boulderAt;
	final Set<String> checked = new HashSet<>();
	// The simulator's strategy switches (duoStrategy.Strategy) that differ from its defaults in the
	// plugin. DuoCoach sets the user's tested version (notes, 28 Nov): b4_split + b4_split_strict,
	// roll_hoard 3, fixers_b4 "west" - West fixes and caps during B4, East caps nothing at B4 and takes
	// up to 3 B rocks for cap pairs in the B5 roll-in.
	boolean b4Split = false;
	boolean b4SplitStrict = false;
	int rollHoard = 2;
	boolean fixersB4West = false;
	/**
	 * Guide-only steps the simulator doesn't model (off in the simulator replay): West takes the B rock
	 * on the way from B3 to B4, and a cap pair leaves out a last flip that would leave the vent heading
	 * away from 50.
	 */
	boolean guideRules = false;
	final double[] rockReady = new double[3];
	final Map<String, Integer> capOwner = new HashMap<>();
	double chamberFreeAt;
	List<Act> pending = new ArrayList<>();
	boolean resetDone;
	boolean h2ChecksPending;
	Boolean cPre;                 // null: not decided; false: skipped; true: under way
	boolean teleported;
	// The players half 1's teleport sent out (by pid), to bring back if it's called off.
	private final boolean[] teleportSent = new boolean[2];
	Integer dNow;                 // the last predicted blow-up (leave times are worked back from it)
	double roll0;
	/** Decisions and events, for the coach's notes. */
	final List<String> log = new ArrayList<>();

	DuoEngine(World world)
	{
		this(world, DuoData.get());
	}

	DuoEngine(World world, DuoData data)
	{
		this.world = world;
		this.data = data;
	}

	// ------------------------------------------------------------ set-up

	/** The opening: East straight to B1 (from the East stairs); West via the A rock and vent and the B vent. */
	void start()
	{
		Player east = players[EAST];
		Player west = players[WEST];
		east.side = 'e';
		east.node = "E";
		west.side = 'w';
		west.node = "W";
		east.steps = new ArrayList<>();
		east.steps.add(Step.of("go", bnode(east, 0)));
		east.steps.add(new Step("mine"));
		west.steps = new ArrayList<>();
		west.steps.add(Step.of("go", "Ach"));
		west.steps.add(Step.of("rock", "A"));
		west.steps.add(Step.pause((START_ROCK_TICKS - ROCK_TAKE) * TICK));
		west.steps.add(Step.of("go", "Av"));
		west.steps.add(Step.of("check", "A"));
		west.steps.add(Step.of("condfix", "A"));
		west.steps.add(Step.of("go", "Bv"));
		west.steps.add(Step.of("check", "B"));
		west.steps.add(Step.of("go", bnode(west, 0)));
		west.steps.add(new Step("mine"));
	}

	// ------------------------------------------------------------ helpers

	void note(String text)
	{
		log.add(String.format("%.1f %s", t, text));
	}

	static int vi(String vent)
	{
		return vent.charAt(0) - 'A';
	}

	static int bit(String vent)
	{
		return 1 << vi(vent);
	}

	int horizon()
	{
		return t < RESET_TIME ? RESET_TIME : LAST_UPDATE;
	}

	double exitSeconds(String node, int boulderIdx)
	{
		return (data.leg(node, "E", boulderIdx) + CLIMB + LOBBY_EXIT) * TICK;
	}

	String bnode(Player p)
	{
		return bnode(p, boulder);
	}

	/** Where p mines boulder i: B1-B3 from its own side (east: B1e/B2e/B3e), B4/B5 the same for both. */
	String bnode(Player p, int i)
	{
		String base = BOULDER_NODES[Math.min(i, 4)];
		return p.side == 'e' && i < 3 ? base + "e" : base;
	}

	List<Player> miners()
	{
		List<Player> out = new ArrayList<>();
		for (Player p : players)
		{
			if (p.mining && p.active())
			{
				out.add(p);
			}
		}
		return out;
	}

	private List<Simulator.FlipEvent> flips(List<Act> acts)
	{
		List<Simulator.FlipEvent> out = new ArrayList<>();
		for (Act a : acts)
		{
			out.add(new Simulator.FlipEvent((int) Math.ceil(Math.max(a.t, t)), bit(a.v)));
		}
		return out;
	}

	private List<Act> withPending(List<Act> actions)
	{
		List<Act> all = new ArrayList<>(pending);
		all.addAll(actions);
		return all;
	}

	double deathRate()
	{
		return deathRate(Collections.emptyList(), horizon());
	}

	double deathRate(List<Act> actions)
	{
		return deathRate(actions, horizon());
	}

	double deathRate(List<Act> actions, int end)
	{
		if (t >= end)
		{
			return 0;
		}
		StrategyPredictor pr = world.predictor();
		return pr == null ? 0 : pr.deathRate(flips(withPending(actions)), end);
	}

	Integer predictDeathTick(int end, double risk)
	{
		StrategyPredictor pr = world.predictor();
		return pr == null ? null : pr.deathTime(end, risk);
	}

	Integer deathTick()
	{
		if (t >= LAST_UPDATE)
		{
			return null;
		}
		if (!pending.isEmpty())
		{
			// A fix is on its way: the first update by which more than exit_risk blow up even with it.
			int end = horizon();
			int u = ((int) Math.floor(t) / 15 + 1) * 15;
			while (u <= end)
			{
				if (deathRate(Collections.emptyList(), u) > EXIT_RISK)
				{
					return u;
				}
				u += 15;
			}
			return null;
		}
		return predictDeathTick(t < RESET_TIME ? horizon() : LAST_UPDATE, EXIT_RISK);
	}

	/** Expected P(blow-up within window s of the reset | the 5:00 stability), dead before 5:00 = 1. */
	double resetRisk(int window, List<Act> acts)
	{
		StrategyPredictor pr = world.predictor();
		if (pr == null)
		{
			return 0;
		}
		return pr.expectedByFinalStability(flips(withPending(acts)), RESET_TIME, data.resetRisk.get(window));
	}

	/** Before 5:00: the first window after the reset whose blow-up chance passes exit_risk. */
	Integer resetDeathTime()
	{
		for (int window : data.resetRisk.keySet())
		{
			if (resetRisk(window, Collections.emptyList()) > EXIT_RISK)
			{
				return RESET_TIME + window;
			}
		}
		return null;
	}

	// ------------------------------------------------------------ time

	/** One pass at time now: leave if due, run steps, the side jobs (C/B run, half-2 checks, cap pairs). */
	void step(double now)
	{
		t = Math.max(t, now);
		for (Player p : players)
		{
			if (p.active() && p.leaveAt != null && t >= p.leaveAt - 1e-9)
			{
				leave(p);
			}
		}
		for (Player p : players)
		{
			runSteps(p);
		}
		maybeCPrecheck();
		maybeH2Checks();
		capDecision();
		for (Player p : players)
		{
			runSteps(p);
		}
		refreshLeaveTimes();
		for (Player p : players)
		{
			if (p.active() && p.leaveAt != null && t >= p.leaveAt - 1e-9)
			{
				leave(p);
				runSteps(p);
			}
		}
	}

	/** The 5:00 reset (the vents re-roll): new checks, fixes landing after it kept. */
	void reset()
	{
		if (resetDone)
		{
			return;
		}
		resetDone = true;
		checked.clear();
		h2ChecksPending = !H2_CHECKS.isEmpty() && !Boolean.TRUE.equals(cPre);
		List<Act> keep = new ArrayList<>();
		for (Act a : pending)
		{
			if (a.t > RESET_TIME)
			{
				keep.add(a);
			}
		}
		pending = keep;
		note("5:00 reset");
	}

	/** Each stability update: maybe send a player on a fix trip; the leave times. */
	void onUpdate()
	{
		if (boulder < 5)
		{
			fixDecision();
		}
		setLeaveTimes();
	}

	// ------------------------------------------------------------ actions

	private void check(Player p, String vent)
	{
		checked.add(vent);
		note("P" + p.pid + " checks " + vent);
	}

	/** After a flip is done: caps, rock use, pending. */
	private void flipped(Player p, String vent, String why)
	{
		p.caps++;
		List<Act> keep = new ArrayList<>();
		for (Act a : pending)
		{
			if (!a.v.equals(vent))
			{
				keep.add(a);
			}
		}
		pending = keep;
		note("P" + p.pid + " " + why + " " + vent + " (caps " + p.caps + ")");
		setLeaveTimes();
	}

	/** A fix: blocking uses that chamber's own rock (or one in hand if the pile is empty). */
	private boolean fix(Player p, String vent, boolean target)
	{
		if (t > CAP_CUTOFF)
		{
			return true;
		}
		// In the game the flip may already show: what it was before is what the fix set out to change.
		boolean blocked = world.early() ? !target : (world.chambers() & bit(vent)) != 0;
		int pile = vi(vent);
		if (!world.flip(p, pile, target, "fix"))
		{
			return false;
		}
		if (!blocked)
		{
			if (rockReady(pile) > t + 1e-9 && p.rocks > 0)
			{
				p.rocks--;
			}
			else
			{
				rockReady[pile] = Math.max(rockReady[pile], t + ROCK_RESPAWN * TICK);
			}
		}
		else if (rockReady(pile) <= t && p.rocks < rocksNeeded(p) + 1)
		{
			// Unblocking on a fix trip: the chamber's rock is right there - take it for the caps later.
			p.rocks++;
			rockReady[pile] = t + (ROCK_TAKE + ROCK_RESPAWN) * TICK;
			delayPlayer(p, ROCK_TAKE * TICK);
		}
		flipped(p, vent, "fix");
		return true;
	}

	double rockReady(int pile)
	{
		return world.rockReady(pile, rockReady[pile]);
	}

	// ------------------------------------------------------------ boulders

	/** The current boulder broke: everyone on to the next (the B5 roll plan after B4, the end after B5). */
	void boulderBroke()
	{
		int i = boulder;
		note(BOULDER_NODES[i] + " breaks");
		for (Player p : players)
		{
			if (p.mining)
			{
				p.mining = false;
				p.busyUntil = t;
			}
		}
		boulder++;
		if (boulder == 5)
		{
			endPlan();
			return;
		}
		boulderAt = t + ROLL_TICKS[i] * TICK;
		if (boulder == 4 && rollPlan())
		{
			return;
		}
		boolean took = false;
		List<Player> order = new ArrayList<>();
		Collections.addAll(order, players);
		order.sort(Comparator.comparingInt(q -> q.rocks));
		for (Player p : order)
		{
			if (!p.active())
			{
				continue;
			}
			if (p.trip != null)
			{
				retargetTrip(p);
				continue;
			}
			String nxt = bnode(p);
			if (nxt.equals("B5") && !took && p.caps < MAX_PAID_CAPS && p.node.equals("B4")
				&& rockReady(1) <= t + 7 * TICK)
			{
				// B4 -> B rock (take it) -> B5, with a cap pair on the way if there's time.
				took = true;
				List<Step> s = new ArrayList<>();
				s.add(Step.of("go", "Br"));
				s.add(Step.of("rock", "B"));
				if (p.caps <= MAX_PAID_CAPS - ROLL_PAIR_LEFT)
				{
					s.add(Step.of("go", "Bch"));
					s.add(Step.of("cap", "B"));
					s.add(Step.of("cap", "B"));
				}
				s.add(Step.of("go", "B5"));
				s.add(new Step("mine"));
				p.steps = s;
				continue;
			}
			if (nxt.equals("B5") && p.rocks > 0 && p.caps <= MAX_PAID_CAPS - 2 && p.node.equals("B4"))
			{
				// Already holding a rock: B4 -> B chamber -> pair -> B5.
				List<Step> s = new ArrayList<>();
				s.add(Step.of("go", "Bch"));
				s.add(Step.of("cap", "B"));
				s.add(Step.of("cap", "B"));
				s.add(Step.of("go", "B5"));
				s.add(new Step("mine"));
				p.steps = s;
				continue;
			}
			if (guideRules && nxt.equals("B4") && p == runner && p.rocks == 0 && p.caps <= MAX_PAID_CAPS - 2
				&& rockReady(1) <= t + (data.leg(p.node, "Br", boulder) + 2) * TICK + 1e-9)
			{
				// West caps during B4: B3 -> B rock (take it, the pile is on the way) -> B4.
				List<Step> s = new ArrayList<>();
				s.add(Step.of("go", "Br"));
				s.add(Step.of("rock", "B"));
				s.add(Step.of("go", "B4"));
				s.add(new Step("mine"));
				p.steps = s;
				continue;
			}
			List<Step> s = new ArrayList<>();
			s.add(Step.of("go", nxt));
			s.add(new Step("mine"));
			p.steps = s;
		}
	}

	/** B4 just broke: a capper (caps at the B chamber while B5 rolls in) and a builder (platforms to B5). */
	private boolean rollPlan()
	{
		List<Player> ps = new ArrayList<>();
		for (Player p : players)
		{
			if (p.active() && p.trip == null && p.node.equals("B4"))
			{
				ps.add(p);
			}
		}
		if (ps.size() < 2 || t >= CAP_CUTOFF - 6 * TICK)
		{
			return false;
		}
		double r0 = t;
		Player bestP = null;
		List<Step> bestPre = null;
		int bestN = 0;
		int[] bestKey = null;
		for (Player c : ps)
		{
			int left = Math.max(0, MAX_PAID_CAPS - c.caps) / 2;
			if (left == 0)
			{
				continue;
			}
			double tt;
			List<Step> pre = new ArrayList<>();
			int rocks = c.rocks;
			if (rockReady(1) <= r0 + 2 * TICK + 1e-9)
			{
				pre.add(Step.of("go", "Br"));
				pre.add(Step.of("rock", "B"));
				pre.add(Step.of("go", "Bch"));
				tt = data.leg("B4", "Br", 3) + ROCK_TAKE + data.leg("Br", "Bch", 3);
				rocks++;
			}
			else
			{
				tt = data.leg("B4", "Bch", 3);
			}
			if (rocks == 0)
			{
				continue;
			}
			double deadline = ROLL_TICKS[3] - ROLL_CAPPER;
			int n = 0;
			while (n < Math.min(rocks, left) && tt + (n + 1) * (BLOCK + UNBLOCK) <= deadline + 1e-9
				&& r0 + (tt + (n + 1) * (BLOCK + UNBLOCK)) * TICK < CAP_CUTOFF)
			{
				n++;
			}
			if (n == 0)
			{
				continue;
			}
			int[] key = {n, c.steps.isEmpty() ? 1 : 0, c.pid};
			if (bestKey == null || compare(key, bestKey) > 0)
			{
				bestKey = key;
				bestP = c;
				bestPre = pre.isEmpty() ? new ArrayList<>(Collections.singletonList(Step.of("go", "Bch"))) : pre;
				bestN = n;
			}
		}
		if (bestP == null)
		{
			return false;
		}
		Player c = bestP;
		Player b = ps.get(0) == c ? ps.get(1) : ps.get(0);
		roll0 = r0;
		List<Step> cs = new ArrayList<>(bestPre);
		for (int k = 0; k < 2 * bestN; k++)
		{
			cs.add(Step.of("cap", "B"));
		}
		cs.add(new Step("gob5"));
		cs.add(new Step("mine"));
		c.steps = cs;
		c.busyUntil = t;
		Step g = Step.of("goto", "B5");
		g.n = ROLL_BUILDER;
		List<Step> bs = new ArrayList<>();
		bs.add(g);
		bs.add(new Step("mine"));
		b.steps = bs;
		b.busyUntil = t;
		note("P" + c.pid + " caps in the B5 roll (" + bestN + " pair" + (bestN > 1 ? "s" : "") + "), P" + b.pid + " builds to B5");
		return true;
	}

	private static int compare(int[] a, int[] b)
	{
		for (int i = 0; i < a.length; i++)
		{
			if (a[i] != b[i])
			{
				return Integer.compare(a[i], b[i]);
			}
		}
		return 0;
	}

	/** The boulder broke while p was on a trip back to it: end the trip at the next boulder instead. */
	private void retargetTrip(Player p)
	{
		Trip trip = p.trip;
		String nxt = bnode(p);
		if (trip.cap)
		{
			List<Step> s = new ArrayList<>();
			for (Step st : p.steps)
			{
				if (!st.is("go") && !st.is("mine"))
				{
					s.add(st);
				}
			}
			s.add(Step.of("go", nxt));
			s.add(new Step("mine"));
			p.steps = s;
			return;
		}
		String frm = trip.startNode;
		DuoData.Trip alt = data.trips.get(frm + "|" + trip.stops + "|" + nxt);
		double oldEnd = trip.start + trip.data.end * TICK;
		double viaOld = oldEnd + data.leg(frm, nxt, boulder) * TICK;
		if (alt != null)
		{
			double newEnd = trip.start + alt.end * TICK;
			if (newEnd >= t && newEnd < viaOld)
			{
				List<Step> s = new ArrayList<>();
				for (Step st : p.steps)
				{
					if (st.is("at"))
					{
						s.add(st);
					}
				}
				s.add(Step.arriveAt(newEnd, nxt));
				s.add(new Step("mine"));
				p.steps = s;
				trip.endNode = nxt;
				return;
			}
		}
		List<Step> s = new ArrayList<>();
		for (Step st : p.steps)
		{
			if (st.is("at") || st.is("arrive_at"))
			{
				s.add(st);
			}
		}
		s.add(Step.of("go", nxt));
		s.add(new Step("mine"));
		p.steps = s;
	}

	// ------------------------------------------------------------ steps

	/** Waits on a step: back to the front, try again at `until`. */
	private void wait(Player p, Step st, double until)
	{
		p.steps.add(0, st);
		p.busyUntil = until;
	}

	void runSteps(Player p)
	{
		int guard = 0;
		while (p.outAt == null && !p.mining && p.busyUntil <= t + 1e-9 && !p.steps.isEmpty())
		{
			if (++guard > 1000)
			{
				throw new IllegalStateException("step loop stuck at t=" + t + ": " + p.steps);
			}
			Step st = p.steps.remove(0);
			if (st.startedAt < 0)
			{
				st.startedAt = t;
			}
			switch (st.kind)
			{
				case "go":
					p.busyUntil = t + data.leg(p.node, st.s, boulder) * TICK;
					p.walkFrom = p.node;
					p.walkStart = t;
					p.node = st.s;
					break;
				case "check":
					if (!world.check(p, vi(st.s)))
					{
						wait(p, st, t + TICK);
						return;
					}
					check(p, st.s);
					p.busyUntil = t + TICK;
					break;
				case "mine":
					if (boulder < 5 && p.node.equals(bnode(p)))
					{
						if (t < boulderAt - 1e-9)
						{
							wait(p, st, boulderAt);
							return;
						}
						p.mining = true;
						p.trip = null;
					}
					else if (boulder < 5)
					{
						List<Step> s = new ArrayList<>();
						s.add(Step.of("go", bnode(p)));
						s.add(new Step("mine"));
						p.steps = s;
					}
					break;
				case "at":
				{
					boolean done = st.what.equals("fix")
						? (world.chambers() & bit(st.s)) != 0 == st.target
						: false;
					// In the game it may be done before the model expects (walked faster) - but a check
					// meant for after the reset waits for it (the vent shows the old value until then).
					boolean sameHalf = (st.t >= RESET_TIME) == (t >= RESET_TIME);
					if (st.t > t + 1e-9 && !(world.early() && sameHalf && (done || st.what.equals("check") && world.known(vi(st.s)))))
					{
						wait(p, st, st.t);
						return;
					}
					if (st.what.equals("fix"))
					{
						if (!fix(p, st.s, st.target))
						{
							wait(p, st, t + TICK);
							return;
						}
					}
					else
					{
						if (!world.check(p, vi(st.s)))
						{
							wait(p, st, t + TICK);
							return;
						}
						check(p, st.s);
						afterTripCheck(p, st.s);
					}
					break;
				}
				case "condfix":
				{
					// Just checked this vent on the way in: fix it now if it's heading away.
					StrategyPredictor pr = world.predictor();
					Integer kv = pr == null ? null : pr.knownEffectiveValue(vi(st.s));
					if (kv != null && kv < 50)
					{
						String ch = st.s + "ch";
						double land = st.s.equals("C") ? 7.0 : 4.2;
						double total = st.s.equals("A") ? 6.72 : st.s.equals("B") ? 5.22 : 9.22;
						double go = data.leg(p.node, ch, boulder);
						double when = t + (go + land) * TICK;
						pending.add(new Act(when, st.s));
						List<Step> s = new ArrayList<>();
						s.add(Step.at(when, "fix", st.s, (world.chambers() & bit(st.s)) == 0));
						s.add(Step.arriveAt(t + (go + total) * TICK, ch));
						s.addAll(p.steps);
						p.steps = s;
						p.node = ch;
					}
					break;
				}
				case "arrive_at":
					if (st.t > t + 1e-9)
					{
						wait(p, st, st.t);
						return;
					}
					p.node = st.s;
					p.trip = null;
					break;
				case "goto":
					p.busyUntil = t + st.n * TICK;
					p.walkFrom = p.node;
					p.walkStart = t;
					p.node = st.s;
					break;
				case "gob5":
					p.busyUntil = Math.max(t + ROLL_CAPPER * TICK, roll0 + ROLL_EARLIEST * TICK);
					p.walkFrom = p.node;
					p.walkStart = t;
					p.node = "B5";
					break;
				case "pause":
					p.busyUntil = t + st.n;
					break;
				case "rock":
				{
					int pile = vi(st.s);
					if (rockReady(pile) > t + 1e-9 && !world.early())
					{
						wait(p, st, rockReady(pile));
						return;
					}
					if (!world.takeRock(p, pile))
					{
						wait(p, st, t + TICK);
						return;
					}
					p.rocks++;
					rockReady[pile] = t + (ROCK_TAKE + ROCK_RESPAWN) * TICK;
					p.busyUntil = t + ROCK_TAKE * TICK;
					break;
				}
				case "cap":
				{
					Integer owner = capOwner.get(st.s);
					if (owner != null && owner != p.pid)
					{
						Player q = players[owner];
						boolean capping = false;
						for (Step x : q.steps)
						{
							capping |= x.is("cap") || x.is("capdone");
						}
						if (!q.active() || !capping)
						{
							owner = null; // stale: that player has moved on
						}
					}
					if (owner != null && owner != p.pid)
					{
						// The other player is capping this chamber: wait your turn.
						wait(p, st, t + TICK);
						return;
					}
					capOwner.put(st.s, p.pid);
					boolean blocked = (world.chambers() & bit(st.s)) != 0;
					if (lastCap(p) && capFlipHurts(st.s, !blocked))
					{
						break;
					}
					if (!blocked && p.rocks == 0)
					{
						break;
					}
					double dur = blocked ? UNBLOCK : BLOCK;
					if (t + dur * TICK > CAP_CUTOFF)
					{
						p.steps.removeIf(x -> x.is("cap"));
						break;
					}
					if (!blocked)
					{
						p.rocks--;
					}
					Step done = Step.of("capdone", st.s);
					done.target = !blocked;
					p.steps.add(0, done);
					p.busyUntil = t + dur * TICK;
					break;
				}
				case "teamcap":
				{
					// End of the game at the B chamber, both players: one flip at a time; blocks use the
					// flipper's rocks, unblocks are free - whoever still needs paid caps takes the unblocks.
					Player other = players[1 - p.pid];
					boolean otherWaits = false;
					for (Step x : other.steps)
					{
						otherWaits |= x.is("teamcap");
					}
					boolean partnerNeeds = other.active() && other.node.equals("Bch") && other.caps < MAX_PAID_CAPS && otherWaits;
					if (t < chamberFreeAt - 1e-9)
					{
						wait(p, st, chamberFreeAt);
						return;
					}
					boolean blocked = (world.chambers() & bit("B")) != 0;
					boolean need = p.caps < MAX_PAID_CAPS;
					boolean act;
					if (blocked)
					{
						act = need;
					}
					else
					{
						act = p.rocks > 0 && (need || partnerNeeds);
						if (!act && need && partnerNeeds && other.rocks > 0)
						{
							wait(p, st, t + TICK); // wait for the partner's block
							return;
						}
					}
					double dur = blocked ? UNBLOCK : BLOCK;
					if (!act || t + dur * TICK > CAP_CUTOFF)
					{
						break; // nothing more to do here: on to the exit
					}
					if (!blocked)
					{
						p.rocks--;
					}
					chamberFreeAt = t + dur * TICK;
					p.steps.add(0, new Step("teamcap"));
					Step done = Step.of("capdone", "B");
					done.target = !blocked;
					p.steps.add(0, done);
					p.busyUntil = t + dur * TICK;
					break;
				}
				case "capdone":
					if (t <= CAP_CUTOFF)
					{
						if (!world.flip(p, vi(st.s), st.target, "cap"))
						{
							wait(p, st, t + TICK);
							return;
						}
						flipped(p, st.s, "cap");
					}
					if (!(p.steps.size() > 0 && p.steps.get(0).is("cap")))
					{
						capOwner.remove(st.s);
					}
					break;
				case "endcap":
					p.trip = null;
					break;
				case "exit":
				{
					p.exiting = true;
					p.busyUntil = t + exitSeconds(p.node, boulder);
					List<Step> s = new ArrayList<>();
					s.add(new Step("out"));
					p.steps = s;
					break;
				}
				case "teleport":
				{
					p.exiting = true;
					p.busyUntil = t + TELEPORT_TICKS * TICK;
					List<Step> s = new ArrayList<>();
					s.add(new Step("out"));
					p.steps = s;
					break;
				}
				case "out":
					p.outAt = t;
					note("P" + p.pid + " out");
					break;
				default:
					throw new IllegalArgumentException(st.kind);
			}
		}
	}

	// ------------------------------------------------------------ leaving

	/**
	 * The latest moment each player can start leaving: before the predicted blow-up (exit_risk; none
	 * while a fix is on its way) and before 10:00. Half 1 (before B3 breaks): teleport.
	 */
	void setLeaveTimes()
	{
		Integer d = deathTick();
		if (t < RESET_TIME && boulder < 3 && pending.isEmpty())
		{
			// Half 1 (teleport out): only when the blow-up is likely, not just possible.
			d = predictDeathTick(RESET_TIME, TELEPORT_RISK);
		}
		if (t < RESET_TIME && boulder >= 3)
		{
			// Waiting for the reset at B4: the new 0-100 vents could blow the mine up soon after it.
			Integer d2 = resetDeathTime();
			if (d2 != null)
			{
				d = d == null ? d2 : Math.min(d, d2);
			}
		}
		dNow = d;
		refreshLeaveTimes();
	}

	/** leave_at from the last predicted blow-up and where each player is now. */
	void refreshLeaveTimes()
	{
		Integer d = dNow;
		for (Player p : players)
		{
			if (!p.active())
			{
				continue;
			}
			boolean half1 = t < RESET_TIME && boulder < 3;
			double deadline = d == null ? GAME_END : Math.min(GAME_END, d);
			if (half1)
			{
				p.leaveAt = deadline - TELEPORT_TICKS * TICK - LEAVE_MARGIN;
				continue;
			}
			double ex = exitFrom(p);
			double la = deadline - ex - LEAVE_MARGIN;
			boolean walking = p.walkFrom != null && p.busyUntil > t && !p.mining && p.trip == null;
			if (walking && la > t)
			{
				// Going away from the exit, it grows by a second a second.
				double back0 = exitSeconds(p.walkFrom, boulder);
				la = Math.min(la, (deadline - LEAVE_MARGIN - back0 + p.walkStart) / 2);
			}
			p.leaveAt = la;
		}
	}

	/** Exit time from where p is: on a trip, finishing it first; mid-walk, the nearer end. */
	double exitFrom(Player p)
	{
		if (p.trip != null && !p.trip.cap && p.busyUntil > t)
		{
			double end = p.trip.start + p.trip.data.end * TICK;
			return Math.max(0.0, end - t) + exitSeconds(p.trip.endNode, boulder);
		}
		double here = exitSeconds(p.node, boulder);
		if (p.walkFrom != null && p.busyUntil > t && !p.mining)
		{
			double back = exitSeconds(p.walkFrom, boulder) + (t - p.walkStart);
			double ahead = exitSeconds(p.node, boulder) + (p.busyUntil - t);
			return Math.min(back, ahead);
		}
		return here;
	}

	void leave(Player p)
	{
		if (t < RESET_TIME && boulder < 3)
		{
			teleportAll("predicted blow-up in half 1");
			return;
		}
		double ex = exitFrom(p);
		p.mining = false;
		p.trip = null;
		p.exiting = true;
		List<Step> s = new ArrayList<>();
		s.add(new Step("out"));
		p.steps = s;
		p.busyUntil = t + ex;
		note("P" + p.pid + " leaves");
	}

	/**
	 * Half 1's teleport is still due: before 5:00 and B3, with the blow-up still likely (or not
	 * known: too many vents still possible).
	 */
	boolean teleportStillDue()
	{
		if (t >= RESET_TIME || boulder >= 3)
		{
			return false;
		}
		StrategyPredictor pr = world.predictor();
		return pr == null || pr.deathTime(RESET_TIME, TELEPORT_RISK) != null;
	}

	/**
	 * Calls off half 1's teleport (the mine is safe enough again, or it's 5:00): the players it sent
	 * out go back to mining their boulder. In the game nobody has left (a player who has is seen
	 * leaving the mine after this).
	 */
	void cancelTeleport(String why)
	{
		if (!teleported)
		{
			return;
		}
		note("teleport called off: " + why);
		teleported = false;
		for (Player p : players)
		{
			if (!teleportSent[p.pid])
			{
				continue;
			}
			teleportSent[p.pid] = false;
			p.exiting = false;
			p.outAt = null;
			p.leaveAt = null;
			p.mining = false;
			p.trip = null;
			p.busyUntil = t;
			List<Step> s = new ArrayList<>();
			if (!p.node.equals(bnode(p)))
			{
				s.add(Step.of("go", bnode(p)));
			}
			s.add(new Step("mine"));
			p.steps = s;
		}
		setLeaveTimes();
	}

	void teleportAll(String why)
	{
		note("teleport: " + why);
		teleported = true;
		for (Player p : players)
		{
			if (p.active())
			{
				teleportSent[p.pid] = true;
				p.mining = false;
				p.trip = null;
				List<Step> s = new ArrayList<>();
				s.add(new Step("teleport"));
				p.steps = s;
				p.busyUntil = t;
			}
		}
	}

	// ------------------------------------------------------------ fixes

	private static final class Option
	{
		final String key;
		final DuoData.Trip trip;
		final List<Act> acts;

		Option(String key, DuoData.Trip trip, List<Act> acts)
		{
			this.key = key;
			this.trip = trip;
			this.acts = acts;
		}
	}

	private static final class Chosen
	{
		final Player p;
		final Option o;
		final double cost;

		Chosen(Player p, Option o, double cost)
		{
			this.p = p;
			this.o = o;
			this.cost = cost;
		}
	}

	private static Set<String> vents(List<Act> acts)
	{
		Set<String> s = new HashSet<>();
		for (Act a : acts)
		{
			s.add(a.v);
		}
		return s;
	}

	/**
	 * Each update: pick the trips (none, or one for either player, or one each) with the least
	 * death risk x death_seconds + (half 1) the 5:00 stability's price + the time lost.
	 */
	void fixDecision()
	{
		double base = deathRate();
		Integer d50 = base >= 0.5 ? predictDeathTick(horizon(), 0.5) : null;
		boolean imminent = base >= 0.5 && d50 != null && d50 - t < 60;
		if (h2ChecksPending && !imminent)
		{
			return; // half 2: check the vents first
		}
		// A vent check on its way: wait for it unless the mine could blow before it lands.
		double lastCheck = -1;
		for (Player p : players)
		{
			for (Step st : p.steps)
			{
				if (st.is("at") && st.what.equals("check"))
				{
					lastCheck = Math.max(lastCheck, st.t);
				}
			}
		}
		if (lastCheck >= 0)
		{
			Integer d = predictDeathTick(horizon(), 0.5);
			if (d == null || d > lastCheck + 30)
			{
				return;
			}
		}
		if (t < RESET_TIME && boulder <= 1 && !imminent)
		{
			for (Player p : players)
			{
				if (!p.mining && p.trip == null)
				{
					for (Step st : p.steps)
					{
						if (st.is("check"))
						{
							return; // still scouting the vents on the way in: wait for what they see
						}
					}
				}
			}
		}
		List<Player> avail = new ArrayList<>();
		for (Player p : new Player[]{runner, players[EAST]})
		{
			if (p.mining && p.active() && p.trip == null && !(fixersB4West && boulder == 3 && !imminent && p.side != 'w'))
			{
				avail.add(p);
			}
		}
		if (avail.isEmpty())
		{
			return;
		}
		boolean half1 = t < RESET_TIME && boulder < 3;
		boolean priceH2 = half1;
		Map<String, Double> cache = new HashMap<>();
		if (!priceH2 && base <= 0)
		{
			return;
		}
		Set<String> pend = new HashSet<>();
		for (Act a : pending)
		{
			pend.add(a.v);
		}
		Map<String, List<Option>> optsAt = new HashMap<>();
		List<Chosen> chosen = new ArrayList<>();
		for (int round = 0; round < avail.size(); round++)
		{
			List<Player> free = new ArrayList<>();
			for (Player p : avail)
			{
				boolean taken = false;
				for (Chosen c : chosen)
				{
					taken |= c.p == p;
				}
				if (!taken)
				{
					free.add(p);
				}
			}
			List<Act> extra = new ArrayList<>();
			double extraTicks = 0;
			for (Chosen c : chosen)
			{
				extra.addAll(c.o.acts);
				extraTicks += c.o.trip.end;
			}
			double noneCost = cost(cache, extra, extraTicks, priceH2);
			Chosen best = null;
			double bestRank = 0;
			Set<String> spots = new LinkedHashSet<>();
			for (Player q : free)
			{
				spots.add(bnode(q));
			}
			List<Player> who = spots.size() > 1 || FIX_UNPAID_PENALTY > 0 ? free : free.subList(0, 1);
			for (Player p : who)
			{
				for (Option o : options(optsAt, bnode(p), pend))
				{
					Set<String> overlap = vents(o.acts);
					overlap.retainAll(vents(extra));
					if (!overlap.isEmpty())
					{
						continue;
					}
					if (!tripSafe(p, o.trip, o.key.split("\\|")[2]))
					{
						continue;
					}
					List<Act> all = new ArrayList<>(extra);
					all.addAll(o.acts);
					double c = cost(cache, all, extraTicks + o.trip.end, priceH2);
					// Fixes count as caps: a player with paid caps left goes before one already at 6.
					double rank = c + (p.caps >= MAX_PAID_CAPS ? FIX_UNPAID_PENALTY : 0.0);
					if (c < noneCost - 1e-9 && (best == null || rank < bestRank))
					{
						best = new Chosen(p, o, c);
						bestRank = rank;
					}
				}
			}
			if (best == null)
			{
				break;
			}
			chosen.add(best);
		}
		if (chosen.isEmpty() && base > 0.2)
		{
			// No single trip helps: one trip each, together - the other player's from when it's next free.
			double noneCost = cost(cache, Collections.emptyList(), 0, priceH2);
			double bestCost = 0;
			List<Chosen> bestPair = null;
			for (Player p1 : avail)
			{
				String here = bnode(p1);
				List<Option> noCheck = new ArrayList<>();
				for (Option o : options(optsAt, here, pend))
				{
					if (!o.key.split("\\|")[1].contains("v"))
					{
						noCheck.add(o);
					}
				}
				Player p2 = players[1 - p1.pid];
				if (!p2.active())
				{
					continue;
				}
				double delay;
				String node2;
				if (p2.mining)
				{
					delay = 0;
					node2 = p2.node;
				}
				else if (p2.trip != null && !p2.trip.cap)
				{
					delay = p2.trip.start + p2.trip.data.end * TICK - t;
					node2 = p2.trip.endNode;
				}
				else
				{
					delay = Math.max(0.0, p2.busyUntil - t);
					node2 = p2.node;
				}
				if (!node2.equals(bnode(p2)))
				{
					continue;
				}
				List<Option> noCheck2 = new ArrayList<>();
				for (Option o : options(optsAt, node2, pend))
				{
					if (!o.key.split("\\|")[1].contains("v"))
					{
						noCheck2.add(o);
					}
				}
				for (Option o : noCheck)
				{
					if (!tripSafe(p1, o.trip, here))
					{
						continue;
					}
					for (Option o2 : noCheck2)
					{
						Set<String> overlap = vents(o.acts);
						overlap.retainAll(vents(o2.acts));
						if (!overlap.isEmpty())
						{
							continue;
						}
						List<Act> all = new ArrayList<>(o.acts);
						for (Act a : o2.acts)
						{
							all.add(new Act(a.t + delay, a.v));
						}
						double c = cost(cache, all, o.trip.end + o2.trip.end, priceH2);
						if (c < noneCost - 1e-9 && (bestPair == null || c < bestCost))
						{
							bestCost = c;
							bestPair = new ArrayList<>();
							bestPair.add(new Chosen(p1, o, c));
							if (avail.contains(p2) && p2 != p1)
							{
								bestPair.add(new Chosen(p2, o2, c));
							}
						}
					}
				}
			}
			if (bestPair != null)
			{
				chosen = bestPair;
			}
		}
		for (Chosen c : chosen)
		{
			startTrip(c.p, c.o.key, c.o.trip);
		}
	}

	private double cost(Map<String, Double> cache, List<Act> acts, double tripTicks, boolean priceH2)
	{
		List<String> parts = new ArrayList<>();
		for (Act a : acts)
		{
			parts.add(a.t + ":" + a.v);
		}
		Collections.sort(parts);
		String key = parts + "|" + Math.round(tripTicks * 100) / 100.0;
		Double c = cache.get(key);
		if (c == null)
		{
			if (priceH2)
			{
				// reset_risk counts candidates dead before 5:00 as 1.
				double r1 = deathRate(acts);
				double r2 = resetRisk(H2_WINDOW, acts);
				c = r1 * DEATH_SECONDS + (r2 - r1) * H2_SECONDS + TRIP_WEIGHT * tripTicks * TICK;
			}
			else
			{
				c = deathRate(acts) * DEATH_SECONDS + TRIP_WEIGHT * tripTicks * TICK;
			}
			cache.put(key, c);
		}
		return c;
	}

	private List<Option> options(Map<String, List<Option>> optsAt, String node, Set<String> pend)
	{
		List<Option> out = optsAt.get(node);
		if (out != null)
		{
			return out;
		}
		out = new ArrayList<>();
		for (Map.Entry<String, DuoData.Trip> e : tripOptions(node))
		{
			List<Act> acts = new ArrayList<>();
			boolean skip = false;
			for (Map.Entry<String, Double> l : e.getValue().lands.entrySet())
			{
				String v = l.getKey();
				if (v.equals("A") || v.equals("B") || v.equals("C"))
				{
					acts.add(new Act(t + l.getValue() * TICK, v));
					skip |= pend.contains(v);
				}
			}
			if (!skip)
			{
				out.add(new Option(e.getKey(), e.getValue(), acts));
			}
		}
		optsAt.put(node, out);
		return out;
	}

	/** trip_guard: p could still finish the trip and get out before the predicted blow-up. */
	private boolean tripSafe(Player p, DuoData.Trip trip, String endNode)
	{
		if (t < RESET_TIME && boulder < 3)
		{
			return true; // half 1: the way out is a teleport
		}
		StrategyPredictor pr = world.predictor();
		Integer d = pr == null ? null : pr.deathTime(LAST_UPDATE, EXIT_RISK);
		if (d == null)
		{
			return true;
		}
		return t + trip.end * TICK + exitSeconds(endNode, boulder) + LEAVE_MARGIN < d;
	}

	private List<Map.Entry<String, DuoData.Trip>> tripOptions(String here)
	{
		List<Map.Entry<String, DuoData.Trip>> out = new ArrayList<>();
		for (Map.Entry<String, DuoData.Trip> e : data.trips.entrySet())
		{
			String[] k = e.getKey().split("\\|");
			if (!k[0].equals(here) || !k[2].equals(here))
			{
				continue;
			}
			String[] names = k[1].split(",");
			int fixes = 0;
			boolean vents = false;
			boolean known = false;
			for (String n : names)
			{
				if (n.equals("A") || n.equals("B") || n.equals("C"))
				{
					fixes++;
				}
				if (n.endsWith("v"))
				{
					vents = true;
					known |= checked.contains(n.substring(0, 1));
				}
			}
			if (fixes == 0 || known)
			{
				continue;
			}
			if (boulder >= 3 && vents)
			{
				continue; // half 2: checks are their own trip
			}
			out.add(e);
		}
		return out;
	}

	void startTrip(Player p, String key, DuoData.Trip trip)
	{
		String[] k = key.split("\\|");
		p.mining = false;
		Trip tr = new Trip();
		tr.start = t;
		tr.startNode = k[0];
		tr.stops = k[1];
		tr.data = trip;
		tr.endNode = k[2];
		p.trip = tr;
		List<Map.Entry<String, Double>> lands = new ArrayList<>(trip.lands.entrySet());
		lands.sort(Comparator.comparingDouble(Map.Entry::getValue));
		List<Step> steps = new ArrayList<>();
		int chambers = world.chambers();
		for (Map.Entry<String, Double> l : lands)
		{
			double when = t + l.getValue() * TICK;
			String name = l.getKey();
			if (name.length() == 1)
			{
				steps.add(Step.at(when, "fix", name, (chambers & bit(name)) == 0));
				pending.add(new Act(when, name));
			}
			else
			{
				steps.add(Step.at(when, "check", name.substring(0, 1), false));
			}
		}
		steps.add(Step.arriveAt(t + trip.end * TICK, k[2]));
		steps.add(new Step("mine"));
		p.steps = steps;
		p.busyUntil = t;
		note("P" + p.pid + " trip " + key + " (" + trip.end + "t)");
	}

	// ------------------------------------------------------------ caps during B4

	/**
	 * B4 (rolling in or being mined): when the B rock is up, the player with the fewest caps (and at
	 * least 2 paid caps left) takes it and caps the B chamber twice (block + unblock: 1 rock, the
	 * chamber ends as it was), then goes back to B4 - while B4 is mined only if the other keeps mining.
	 */
	void capDecision()
	{
		if (boulder != 3 || t >= CAP_CUTOFF - 6 * TICK)
		{
			return;
		}
		boolean pileUp = rockReady(1) <= t + 1e-9;
		boolean anyHeld = false;
		for (Player p : players)
		{
			anyHeld |= p.rocks > 0;
		}
		if (!pileUp && !anyHeld)
		{
			return;
		}
		boolean waiting = t < boulderAt;
		for (Player p : players)
		{
			if (p.trip != null)
			{
				return;
			}
		}
		List<Player> cands = new ArrayList<>();
		Set<Integer> hoarders = new HashSet<>();
		for (Player p : players)
		{
			if (!p.active() || !p.node.equals("B4"))
			{
				continue;
			}
			if (b4Split && p.side == 'e' && (!waiting || b4SplitStrict))
			{
				// b4_split: the east player doesn't pair at B4 - it takes B rocks for the B5 roll-in.
				if (!pileUp || p.rocks >= Math.min(rollHoard, rocksNeeded(p)))
				{
					continue;
				}
				hoarders.add(p.pid);
			}
			else if (p.caps > MAX_PAID_CAPS - 2)
			{
				continue;
			}
			Player other = players[1 - p.pid];
			if (waiting)
			{
				if (p.mining || !p.firstStepIsMine())
				{
					continue;
				}
			}
			else if (!p.mining || !other.mining)
			{
				continue;
			}
			if (!pileUp && p.rocks == 0)
			{
				continue;
			}
			Double d = cPrecheckDepart();
			if (p == cPrePlayer() && d != null && t + 14 * TICK > d)
			{
				continue; // its C/B check run leaves before the pair would be done
			}
			cands.add(p);
		}
		if (cands.isEmpty())
		{
			return;
		}
		if (!waiting && t >= RESET_TIME && deathRate() > 0.02)
		{
			return; // the mine needs fixing: leave the players free for that
		}
		Player p = Collections.min(cands, Comparator.<Player>comparingInt(q -> hoarders.contains(q.pid) ? 1 : 0)
			.thenComparingInt(q -> q.caps + 2 * q.rocks).thenComparingInt(q -> q.pid));
		p.mining = false;
		Trip tr = new Trip();
		tr.cap = true;
		p.trip = tr;
		List<Step> s = new ArrayList<>();
		if (hoarders.contains(p.pid))
		{
			s.add(Step.of("go", "Br"));
			s.add(Step.of("rock", "B"));
			s.add(Step.of("go", "B4"));
			s.add(new Step("endcap"));
			s.add(new Step("mine"));
			p.steps = s;
			p.busyUntil = t;
			return;
		}
		if (p.rocks == 0)
		{
			s.add(Step.of("go", "Br"));
			s.add(Step.of("rock", "B"));
		}
		s.add(Step.of("go", "Bch"));
		s.add(Step.of("cap", "B"));
		s.add(Step.of("cap", "B"));
		s.add(Step.of("go", "B4"));
		s.add(new Step("endcap"));
		s.add(new Step("mine"));
		p.steps = s;
		p.busyUntil = t;
		note("P" + p.pid + " cap pair");
	}

	// ------------------------------------------------------------ the C/B check run

	/** No cap flip queued after the one being done now. */
	static boolean lastCap(Player p)
	{
		for (Step x : p.steps)
		{
			if (x.is("cap"))
			{
				return false;
			}
		}
		return true;
	}

	/**
	 * Flipping vent's chamber to blocked (target) would leave it heading away from 50 - below 50 and
	 * open, or above 50 and blocked - outside the 41-59 range where it barely moves. A cap pair ends
	 * as the chamber was; when that's the wrong way, its last flip is left out (one cap, a fix too).
	 */
	boolean capFlipHurts(String vent, boolean target)
	{
		if (!guideRules)
		{
			return false;
		}
		StrategyPredictor pr = world.predictor();
		Integer eff = pr == null ? null : pr.knownEffectiveValue(vi(vent));
		if (eff == null)
		{
			return false;
		}
		boolean blockedNow = (world.chambers() & bit(vent)) != 0;
		int raw = blockedNow ? 100 - eff : eff;
		int after = target ? 100 - raw : raw;
		return after < 50 && !VentRules.inFreezeRange(raw);
	}

	/** Who does the C/B check run: the east player. */
	Player cPrePlayer()
	{
		for (Player p : players)
		{
			if (p.side == 'e')
			{
				return p;
			}
		}
		return runner;
	}

	private String cOrigin(Player r)
	{
		if (r.node.equals("B3") || r.node.equals("B3e"))
		{
			return r.node;
		}
		if (("B3".equals(r.walkFrom) || "B3e".equals(r.walkFrom)) && r.busyUntil > t + 1e-9 && t - r.walkStart < 1e-6)
		{
			return r.walkFrom;
		}
		return bnode(r);
	}

	private String cPrecheckKey(String origin)
	{
		String here = origin != null ? origin : cOrigin(cPrePlayer());
		StringBuilder order = new StringBuilder();
		for (char v : H2_CHECKS.toCharArray())
		{
			order.append(order.length() == 0 ? "" : ",").append(v).append('v');
		}
		return here + "|" + order + "|B4";
	}

	/** When the C/B run must leave so its C check lands just before 5:00, or null. */
	Double cPrecheckDepart()
	{
		if (cPre != null || resetDone || (boulder != 2 && boulder != 3))
		{
			return null;
		}
		DuoData.Trip trip = data.trips.get(cPrecheckKey(null));
		if (trip == null)
		{
			return null;
		}
		return RESET_TIME - (trip.lands.get("Cv") + 0.5) * TICK;
	}

	void maybeCPrecheck()
	{
		Double d = cPrecheckDepart();
		if (d == null || t < d - 1e-9)
		{
			return;
		}
		Player r = cPrePlayer();
		if (checked.contains("C") || t > d + 2 * TICK || !r.active())
		{
			cPre = false;
			return;
		}
		String origin = cOrigin(r);
		boolean justLeft = r.node.equals("B4") && (origin.equals("B3") || origin.equals("B3e"));
		if (r.trip != null || !(r.mining || r.firstStepIsMine()))
		{
			return; // busy (e.g. a fix trip): try again until too late
		}
		if (r.busyUntil > t + 1e-9 && !justLeft)
		{
			return; // still walking to B4
		}
		if (!origin.equals("B4"))
		{
			cPre = false;
			return;
		}
		String key = cPrecheckKey(origin);
		DuoData.Trip trip = data.trips.get(key);
		r.node = origin;
		cPre = true;
		startTrip(r, key, trip);
		// The C check lands just before 5:00: wait there and check C again after the reset.
		int i = 0;
		while (!(r.steps.get(i).is("at") && r.steps.get(i).what.equals("check") && r.steps.get(i).s.equals("C")))
		{
			i++;
		}
		double w = r.steps.get(i).t;
		double again = RESET_TIME + TICK;
		double shift = again - w;
		List<Step> ns = new ArrayList<>(r.steps.subList(0, i + 1));
		ns.add(Step.at(again, "check", "C", false));
		for (Step st : r.steps.subList(i + 1, r.steps.size()))
		{
			Step c = st.copy();
			if (st.is("at") || st.is("arrive_at"))
			{
				c.t = st.t + shift;
			}
			ns.add(c);
		}
		r.steps = ns;
		r.trip.data = new DuoData.Trip(trip.lands, trip.end + shift / TICK);
		note("P" + r.pid + " leaves for C before 5:00 (check at " + String.format("%.1f", w) + "s and " + String.format("%.1f", again) + "s)");
	}

	/** After the reset (if the C/B run didn't go before it): the east player checks C then B from B4. */
	void maybeH2Checks()
	{
		if (!h2ChecksPending || boulder >= 5 || t < RESET_TIME)
		{
			return;
		}
		Player r = cPrePlayer();
		if (!r.active())
		{
			r = players[1 - r.pid];
		}
		if (!r.mining || r.trip != null)
		{
			return; // wait for it (e.g. finishing a cap pair)
		}
		String here = bnode(r);
		StringBuilder order = new StringBuilder();
		for (char v : H2_CHECKS.toCharArray())
		{
			order.append(order.length() == 0 ? "" : ",").append(v).append('v');
		}
		String end = here.equals("B4") ? H2_CHECKS_END : here;
		String key = here + "|" + order + "|" + end;
		DuoData.Trip trip = data.trips.get(key);
		if (trip == null)
		{
			h2ChecksPending = false;
			return;
		}
		if (!tripSafe(r, trip, end))
		{
			return;
		}
		h2ChecksPending = false;
		startTrip(r, key, trip);
	}

	// ------------------------------------------------------------ the end

	/** B5 done: each player to the B chamber (via the B rock if they need one), caps, out the East stairs. */
	private void endPlan()
	{
		for (Player p : players)
		{
			if (!p.active())
			{
				continue;
			}
			p.mining = false;
			p.trip = null;
			int left = Math.max(0, MAX_PAID_CAPS - p.caps);
			List<Step> s = new ArrayList<>();
			if (left > 0 && p.rocks == 0 && (world.chambers() & bit("B")) == 0)
			{
				s.add(Step.of("go", "Br"));
				s.add(Step.of("rock", "B"));
				s.add(Step.of("go", "Bch"));
			}
			else
			{
				s.add(Step.of("go", "Bch"));
			}
			s.add(new Step("teamcap"));
			s.add(new Step("exit"));
			p.steps = s;
			p.busyUntil = Math.max(p.busyUntil, t);
		}
	}

	/**
	 * A vent checked on a "check, then fix it" trip: if it turns out not to need the fix (heading
	 * towards 50), drop the rest of the trip and go back to the boulder from the vent.
	 */
	private void afterTripCheck(Player p, String vent)
	{
		if (p.trip == null || p.trip.cap || p.trip.data == null)
		{
			return;
		}
		Step nxt = null;
		for (Step st : p.steps)
		{
			if (st.is("at"))
			{
				nxt = st;
				break;
			}
		}
		if (nxt == null || !nxt.what.equals("fix") || !nxt.s.equals(vent))
		{
			return;
		}
		StrategyPredictor pr = world.predictor();
		Integer kv = pr == null ? null : pr.knownEffectiveValue(vi(vent));
		if (kv == null || kv < 50)
		{
			return; // it does need fixing: carry on
		}
		String here = p.trip.endNode;
		String half = t < RESET_TIME ? "" : "N";
		double back = data.leg(vent + "v" + half, here, boulder);
		Set<String> dropped = new HashSet<>();
		for (Step st : p.steps)
		{
			if (st.is("at") && st.what.equals("fix"))
			{
				dropped.add(st.s);
			}
		}
		pending.removeIf(a -> dropped.contains(a.v));
		List<Step> s = new ArrayList<>();
		s.add(Step.arriveAt(t + back * TICK, here));
		s.add(new Step("mine"));
		p.steps = s;
		p.trip.data = new DuoData.Trip(Collections.emptyMap(), (t - p.trip.start) / TICK + back);
		note("P" + p.pid + " " + vent + " is fine: back to " + here);
	}

	/** Pushes p's remaining timed trip steps back (an extra action mid-trip). */
	private void delayPlayer(Player p, double seconds)
	{
		Set<String> later = new HashSet<>();
		for (Step st : p.steps)
		{
			if (st.is("at"))
			{
				st.t += seconds;
				if (st.what.equals("fix"))
				{
					later.add(st.s);
				}
			}
			else if (st.is("arrive_at"))
			{
				st.t += seconds;
			}
		}
		if (p.trip != null && p.trip.data != null)
		{
			p.trip.start += seconds;
		}
		p.busyUntil = Math.max(p.busyUntil, t) + seconds;
		List<Act> np = new ArrayList<>();
		for (Act a : pending)
		{
			np.add(later.contains(a.v) ? new Act(a.t + seconds, a.v) : a);
		}
		pending = np;
	}

	/** Rocks p needs for its remaining paid caps (each block uses one; unblocks are free). */
	int rocksNeeded(Player p)
	{
		return (Math.max(0, MAX_PAID_CAPS - p.caps) + 1) / 2;
	}

	/** Copies of the log since last time. */
	List<String> takeLog()
	{
		List<String> out = new ArrayList<>(log);
		log.clear();
		return out;
	}
}
