package com.ultimatevm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The duo strategy coach for one role (West or East). It runs {@link DuoEngine} - the simulator's
 * duo strategy, both players - against what the game shows: a check is done once the vent shows, a
 * fix or cap once the chamber has flipped, a rock once it's in your hands, a boulder once it breaks.
 * Your partner's steps are taken as done when the mine shows them (or, if it never does, after a
 * while). The instruction is your role's next step; the detail says what your partner is doing.
 */
final class DuoCoach implements Coach
{
	private static final double TICK = DuoEngine.TICK;
	private static final int U = VentRules.UNKNOWN;
	/** How long the partner's check or flip may be late before it's taken as skipped. */
	static final double PARTNER_PATIENCE = 20.0;
	// Your own fix (or cap) not made this long after it was due: you didn't go, and the coach plans afresh.
	static final double OWN_FIX_PATIENCE = 30.0;
	private static final String[] VENT = {"A", "B", "C"};

	private final boolean west;
	private final StrategyCoach.PredictorSource predictors;
	private java.util.concurrent.Executor background;

	// Engine state (only touched while processing, under `work`).
	private final Object work = new Object();
	private DuoEngine engine;
	private PluginWorld world;
	private String lastPlace;
	// What half 1's teleport was last checked against (it's checked again when any of it changes).
	private int teleportCheckedChamber = -1;
	private int[] teleportCheckedVents;
	// The reset count this engine state belongs to.
	private int appliedResets;

	// Hand-over between the game thread and the processing.
	private final Object lock = new Object();
	private StrategyCoach.Observation latest;
	private boolean updatePending;
	private int broken;
	private boolean mineScaled;
	private boolean running;
	// Resets asked for: the processing clears its engine state when it sees a new one, and drops
	// results worked out for a game that has since been reset.
	private int resets;
	private final List<String> log = new ArrayList<>();
	private volatile StrategyCoach.Instruction shown;

	DuoCoach(boolean west, StrategyCoach.PredictorSource predictors)
	{
		this.west = west;
		this.predictors = predictors;
	}

	@Override
	public String kind()
	{
		return west ? "duo-west" : "duo-east";
	}

	private String me()
	{
		return west ? "West" : "East";
	}

	private static String role(int pid)
	{
		return pid == DuoEngine.WEST ? "West" : "East";
	}

	@Override
	public StrategyCoach.Instruction lobbyInstruction()
	{
		return lobbyInstruction(west);
	}

	static StrategyCoach.Instruction lobbyInstruction(boolean west)
	{
		StrategyCoach.Instruction i = west
			? new StrategyCoach.Instruction(CoachAction.START, MineLayout.Spot.STAIRS_WEST, "Go down the West stairs",
				"Duo West: take the A rock, check A and B, then mine B1 from the west", false)
			: new StrategyCoach.Instruction(CoachAction.START, MineLayout.Spot.STAIRS_EAST, "Go down the East stairs",
				"Duo East: mine B1 from the east", false);
		i.next = west ? "Take a rock from the A pile" : "Mine boulder 1";
		return i;
	}

	@Override
	public void setBackground(java.util.concurrent.Executor background)
	{
		this.background = background;
	}

	@Override
	public boolean isWorking()
	{
		synchronized (lock)
		{
			return running;
		}
	}

	@Override
	public void reset()
	{
		// Never waits for the processing (it can take a while): the engine state is cleared by the
		// processing itself, before its next observation.
		synchronized (lock)
		{
			resets++;
			latest = null;
			updatePending = false;
			broken = 0;
			mineScaled = false;
			log.clear();
			shown = null;
		}
	}

	/** Clears the engine state for a new game (under `work`). */
	private void clearEngine()
	{
		engine = null;
		world = null;
		lastPlace = null;
		teleportOut[0] = null;
		teleportOut[1] = null;
		fixRockPile = -1;
		rockAfterPile = -1;
		rockTrip = null;
		rockTripWanted = false;
		teleportCheckedChamber = -1;
		teleportCheckedVents = null;
	}

	@Override
	public void onBoulderBroken(int number, StrategyCoach.Observation o)
	{
		synchronized (lock)
		{
			broken = Math.max(broken, number);
		}
	}

	@Override
	public void onMineScaled()
	{
		synchronized (lock)
		{
			mineScaled = true;
		}
	}

	@Override
	public int getBouldersBroken()
	{
		synchronized (lock)
		{
			return broken;
		}
	}

	@Override
	public List<String> takeLog()
	{
		synchronized (lock)
		{
			List<String> out = new ArrayList<>(log);
			log.clear();
			return out;
		}
	}

	@Override
	public StrategyCoach.Instruction update(StrategyCoach.Observation o)
	{
		boolean start;
		synchronized (lock)
		{
			latest = o;
			updatePending |= o.stabilityUpdate;
			start = !running;
			running = true;
		}
		if (start)
		{
			if (background == null)
			{
				drain();
			}
			else
			{
				background.execute(this::drain);
			}
		}
		StrategyCoach.Instruction i = shown;
		return i != null ? i : waiting();
	}

	private static StrategyCoach.Instruction waiting()
	{
		return new StrategyCoach.Instruction(CoachAction.WAIT, null, "Working out the next step", null, false);
	}

	/** Processes the latest observation (and any newer that arrives meanwhile). */
	private void drain()
	{
		while (true)
		{
			StrategyCoach.Observation o;
			boolean update;
			int brokenNow;
			boolean scaled;
			int game;
			synchronized (lock)
			{
				if (latest == null)
				{
					running = false;
					return;
				}
				o = latest;
				latest = null;
				update = updatePending;
				updatePending = false;
				brokenNow = broken;
				scaled = mineScaled;
				game = resets;
			}
			List<String> notes;
			StrategyCoach.Instruction next = null;
			synchronized (work)
			{
				if (appliedResets != game)
				{
					clearEngine();
					appliedResets = game;
				}
				try
				{
					next = process(o, update, brokenNow, scaled);
				}
				catch (RuntimeException e)
				{
					if (engine != null)
					{
						engine.note("coach error: " + e);
					}
				}
				notes = engine == null ? Collections.emptyList() : engine.takeLog();
			}
			synchronized (lock)
			{
				if (game != resets)
				{
					continue; // reset meanwhile: this was the previous game
				}
				if (next != null)
				{
					shown = next;
				}
				for (String n : notes)
				{
					log.add(n.replace("P0", "East").replace("P1", "West"));
				}
			}
		}
	}

	// ------------------------------------------------------------ the game -> the engine

	/** Moves the engine on to this observation; returns the step to show. */
	private StrategyCoach.Instruction process(StrategyCoach.Observation o, boolean update, int brokenNow, boolean scaled)
	{
		if (engine == null)
		{
			world = new PluginWorld();
			engine = new DuoEngine(world);
			simulatorSettings(engine);
			engine.guideRules = true;
			engine.t = o.now;
			engine.start();
			lastPlace = west ? "start" : "E stair";
		}
		world.o = o;
		world.local = engine.players[west ? DuoEngine.WEST : DuoEngine.EAST];
		DuoEngine.Player mine = world.local;
		DuoEngine.Player partner = engine.players[west ? DuoEngine.EAST : DuoEngine.WEST];
		world.takeNewRocks(o);
		mine.rocks = o.rocksInHand;
		mine.caps = o.capsMade;
		engine.t = Math.max(engine.t, o.now);
		if (o.now >= DuoEngine.RESET_TIME && !engine.resetDone)
		{
			engine.reset();
		}
		while (engine.boulder < Math.min(5, brokenNow))
		{
			engine.boulderBroke();
		}
		if (partner.outAt == null && (o.playerCount < 2 || scaled))
		{
			// The partner has left: carry on alone (the mine stays scaled to two: leave).
			partner.outAt = o.now;
			partner.mining = false;
			partner.steps.clear();
			engine.note("P" + partner.pid + " has left");
			if (scaled && mine.active())
			{
				engine.leave(mine);
			}
		}
		// Your unblocking fix with a rock to take after it is done: take the rock now.
		if (fixRockPile >= 0 && ((o.chamberStatus >> fixRockPile) & 1) == 0)
		{
			rockAfterPile = fixRockPile;
			rockAfterDetail = "for the caps later";
			rockAfterHad = o.rocksInHand;
			rockAfterUntil = o.now + ROCK_AFTER_FIX_SECONDS;
		}
		trackRockTrip(mine, o);
		if (rockAfterPile >= 0 && (o.rocksInHand > rockAfterHad || o.now > rockAfterUntil))
		{
			rockAfterPile = -1;
		}
		if (update)
		{
			engine.onUpdate();
		}
		checkTeleport(o, update);
		engine.step(o.now);
		// Your rocks and caps are what the game shows (the engine counts its own as it goes).
		mine.rocks = o.rocksInHand;
		mine.caps = o.capsMade;
		return instruction(o);
	}

	/**
	 * Half 1's teleport stands only while the blow-up is still likely: checked again whenever
	 * stability updates, a chamber flips or a vent is seen, and called off at 5:00.
	 */
	private void checkTeleport(StrategyCoach.Observation o, boolean update)
	{
		if (!engine.teleported)
		{
			return;
		}
		boolean changed = update || o.chamberStatus != teleportCheckedChamber
			|| !java.util.Arrays.equals(o.rawVents, teleportCheckedVents);
		if (o.now < DuoEngine.RESET_TIME && !changed)
		{
			return;
		}
		teleportCheckedChamber = o.chamberStatus;
		teleportCheckedVents = o.rawVents == null ? null : o.rawVents.clone();
		if (!engine.teleportStillDue())
		{
			engine.cancelTeleport(o.now >= DuoEngine.RESET_TIME ? "it's 5:00" : "the blow-up isn't likely any more");
			teleportOut[0] = null;
			teleportOut[1] = null;
		}
	}

	/** The game seen by the engine: what the plugin observes, and confirmations of each action. */
	private final class PluginWorld implements DuoEngine.World
	{
		StrategyCoach.Observation o;
		DuoEngine.Player local;
		private final int[] rocksSeen = new int[3];
		private final int[] credits = new int[3];
		// Since when a check / flip that is due has been waited for (by vent; -1 = not waiting).
		private final double[] checkSince = {-1, -1, -1};
		private final double[] flipSince = {-1, -1, -1};

		void takeNewRocks(StrategyCoach.Observation obs)
		{
			for (int i = 0; i < 3; i++)
			{
				int n = obs.rocksTaken == null ? 0 : obs.rocksTaken[i];
				credits[i] += Math.max(0, n - rocksSeen[i]);
				rocksSeen[i] = Math.max(rocksSeen[i], n);
			}
		}

		@Override
		public StrategyPredictor predictor()
		{
			return predictors.get(o);
		}

		@Override
		public int chambers()
		{
			return o.chamberStatus;
		}

		@Override
		public int stability()
		{
			return o.stability;
		}

		@Override
		public boolean early()
		{
			return true;
		}

		@Override
		public boolean known(int vent)
		{
			return o.rawVents[vent] != U;
		}

		@Override
		public boolean check(DuoEngine.Player p, int vent)
		{
			if (o.rawVents[vent] != U)
			{
				checkSince[vent] = -1;
				return true;
			}
			return p != local && patience(checkSince, vent, PARTNER_PATIENCE);
		}

		@Override
		public boolean flip(DuoEngine.Player p, int vent, boolean target, String why)
		{
			if (((o.chamberStatus >> vent) & 1) == (target ? 1 : 0))
			{
				flipSince[vent] = -1;
				return true;
			}
			if (p == local)
			{
				return patience(flipSince, vent, OWN_FIX_PATIENCE);
			}
			return patience(flipSince, vent, PARTNER_PATIENCE);
		}

		/** Waited this long (from the first ask, once the step is due) for a check or flip that hasn't shown. */
		private boolean patience(double[] since, int vent, double seconds)
		{
			if (since[vent] < 0)
			{
				since[vent] = o.now;
				return false;
			}
			if (o.now - since[vent] >= seconds)
			{
				since[vent] = -1;
				return true;
			}
			return false;
		}

		@Override
		public boolean takeRock(DuoEngine.Player p, int pile)
		{
			if (p != local)
			{
				return true;
			}
			if (credits[pile] > 0)
			{
				credits[pile]--;
				return true;
			}
			return false;
		}

		@Override
		public double rockReady(int pile, double modelGuess)
		{
			if (o.rockAvailable == null)
			{
				return modelGuess;
			}
			return o.rockAvailable[pile] ? Math.min(modelGuess, o.now) : Math.max(modelGuess, o.now + TICK);
		}
	}

	// ------------------------------------------------------------ the engine -> the instruction

	/** One thing to do, as the player sees it. */
	private static final class Entry
	{
		final CoachAction action;
		final MineLayout.Spot spot;
		final String text;
		final String place;
		String detail;

		Entry(CoachAction action, MineLayout.Spot spot, String text, String place)
		{
			this.action = action;
			this.spot = spot;
			this.text = text;
			this.place = place;
		}
	}

	// Unblocking a chamber on a fix with its rock pile up: take the rock there for the caps later (the
	// engine counts it taken). fixRockPile: your fix step coming up has one; rockAfterPile: done, take it.
	private int fixRockPile = -1;
	private int rockAfterPile = -1;
	private int rockAfterHad;
	private double rockAfterUntil;
	private String rockAfterDetail = "for the caps later";
	static final double ROCK_AFTER_FIX_SECONDS = 15.0;

	private StrategyCoach.Instruction instruction(StrategyCoach.Observation o)
	{
		DuoEngine.Player me = world.local;
		fixRockPile = -1;
		DuoEngine.Player partner = engine.players[1 - me.pid];
		List<Entry> plan = entries(me, o);
		if (plan.isEmpty())
		{
			return new StrategyCoach.Instruction(CoachAction.WAIT, null, me.outAt != null ? "Out of the mine" : "Waiting", null, false);
		}
		Entry e = plan.get(0);
		String detail = e.detail;
		if (e.action == CoachAction.MINE_BOULDER && partner.active() && !partner.mining)
		{
			List<Entry> theirs = entries(partner, o);
			if (!theirs.isEmpty() && theirs.get(0).action != CoachAction.MINE_BOULDER)
			{
				String p = role(partner.pid) + ": " + lower(theirs.get(0).text);
				detail = detail == null ? p : detail + "; " + p;
			}
		}
		boolean urgent = e.action == CoachAction.LEAVE || e.action == CoachAction.TELEPORT;
		StrategyCoach.Instruction i = new StrategyCoach.Instruction(e.action, e.spot, e.text, detail, urgent);
		i.next = plan.size() > 1 ? plan.get(1).text : null;
		i.place = e.place;
		i.nextPlace = plan.size() > 1 ? plan.get(1).place : null;
		if (shown != null && shown.place != null && !java.util.Objects.equals(shown.place, e.place)
			&& !java.util.Objects.equals(shown.text, e.text))
		{
			// The last step's place is where you're coming from.
			lastPlace = shown.place;
		}
		i.from = lastPlace;
		return i;
	}

	// Your C/B check run (East, around 5:00): coming back past the B pile, take a rock for the caps
	// after B4. rockTrip: the trip it's for; rockTripTaken: B rocks you'd taken when it set off.
	private DuoEngine.Trip rockTrip;
	private int rockTripTaken;
	private boolean rockTripWanted;

	private boolean rockOnWayBack(DuoEngine.Player p, StrategyCoach.Observation o)
	{
		DuoEngine.Trip tr = p.trip;
		boolean want = tr != null && !tr.cap && tr == rockTrip && tr.stops != null && tr.stops.contains("Bv")
			&& tr.endNode != null && (tr.endNode.equals("B4") || tr.endNode.equals("B5"))
			&& engine.t < DuoEngine.CAP_CUTOFF && o.rocksTaken != null && o.rocksTaken[1] == rockTripTaken
			&& p.rocks < engine.rocksNeeded(p) && engine.rockReady(1) <= engine.t + 5 * DuoEngine.TICK;
		rockTripWanted = want;
		return want;
	}

	/** Each update: a new trip of yours starts the count; one that ended with the rock still wanted keeps it up a little. */
	private void trackRockTrip(DuoEngine.Player mine, StrategyCoach.Observation o)
	{
		if (mine.trip != rockTrip)
		{
			if (rockTrip != null && rockTripWanted && rockAfterPile < 0 && o.rocksTaken != null && o.rocksTaken[1] == rockTripTaken)
			{
				rockAfterPile = 1;
				rockAfterDetail = "on the way back, for the caps after B4";
				rockAfterHad = o.rocksInHand;
				rockAfterUntil = o.now + ROCK_AFTER_FIX_SECONDS;
			}
			rockTrip = mine.trip;
			rockTripTaken = o.rocksTaken == null ? 0 : o.rocksTaken[1];
			rockTripWanted = false;
		}
	}

	private static boolean isLastCap(DuoEngine.Player p, DuoEngine.Step st)
	{
		boolean after = false;
		for (DuoEngine.Step x : p.steps)
		{
			if (x == st)
			{
				after = true;
			}
			else if (after && x.is("cap"))
			{
				return false;
			}
		}
		return true;
	}

	/**
	 * The simulator settings the guide plays: the user's tested duo version (simulator notes,
	 * 28 Nov 2026) - West fixes and caps during B4, East caps nothing at B4 and takes up to 3 B rocks
	 * for the B5 roll-in. DuoEngineReplayTest checks these against the simulator run the same way.
	 */
	static void simulatorSettings(DuoEngine engine)
	{
		engine.b4Split = true;
		engine.b4SplitStrict = true;
		engine.rollHoard = 3;
		engine.fixersB4West = true;
	}

	private Entry takeRock(int pile, String detail)
	{
		String name = String.valueOf((char) ('A' + pile));
		Entry e = new Entry(CoachAction.TAKE_ROCK, MineLayout.Spot.rock(pile), "Take a rock from the " + name + " pile", place(name + "r"));
		e.detail = detail;
		return e;
	}

	private static String lower(String s)
	{
		return s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1);
	}

	/** The player's steps as things to do, in order (walking folded into where it leads). */
	private List<Entry> entries(DuoEngine.Player p, StrategyCoach.Observation o)
	{
		List<Entry> out = new ArrayList<>();
		if (p.outAt != null)
		{
			return out;
		}
		boolean north = engine.boulder >= 3;
		if (p == world.local && rockAfterPile >= 0 && !p.exiting)
		{
			out.add(takeRock(rockAfterPile, rockAfterDetail));
		}
		if (p.exiting)
		{
			out.add(engine.teleported && engine.t < DuoEngine.RESET_TIME || teleportOut(p)
				? new Entry(CoachAction.TELEPORT, null, "Teleport out", null)
				: leave());
			return out;
		}
		if (p.mining)
		{
			out.add(mine(p, engine.bnode(p), o));
		}
		String node = p.node;
		int chamberB = (o.chamberStatus >> 1) & 1;
		for (DuoEngine.Step st : p.steps)
		{
			switch (st.kind)
			{
				case "go":
				case "arrive_at":
					node = st.s;
					break;
				case "check":
					out.add(check(DuoEngine.vi(st.s), north, null));
					break;
				case "at":
					if (st.what.equals("fix"))
					{
						int v = DuoEngine.vi(st.s);
						out.add(new Entry(CoachAction.FIX_CHAMBER, MineLayout.Spot.chamber(v),
							"Fix the " + st.s + " chamber", place(st.s + "ch")));
						out.get(out.size() - 1).detail = st.target ? "block it" : "unblock it";
						if (!st.target && engine.t < DuoEngine.CAP_CUTOFF && engine.rockReady(v) <= st.t + 1e-9
							&& p.rocks < engine.rocksNeeded(p) + 1)
						{
							out.get(out.size() - 1).detail = "unblock it, then take a rock from the " + st.s + " pile";
							out.add(takeRock(v, "for the caps later"));
							if (p == world.local && fixRockPile < 0)
							{
								fixRockPile = v;
							}
						}
					}
					else
					{
						int v = DuoEngine.vi(st.s);
						String when = st.t > engine.t + 1 ? at(st.t) : null;
						out.add(check(v, north || st.t >= DuoEngine.RESET_TIME, when));
					}
					break;
				case "mine":
					if (p == world.local && rockOnWayBack(p, o))
					{
						out.add(takeRock(1, "on the way back, for the caps after B4"));
					}
					out.add(mine(p, node.matches("B[1-5]e?") ? node : engine.bnode(p), o));
					return out;
				case "rock":
				{
					out.add(takeRock(DuoEngine.vi(st.s), null));
					break;
				}
				case "cap":
				case "capdone":
				{
					boolean block = st.is("capdone") ? st.target : chamberB == 0;
					if (st.is("cap") && isLastCap(p, st) && engine.capFlipHurts(st.s, block))
					{
						break; // left out: it would undo a good chamber state
					}
					Entry c = new Entry(CoachAction.CAP_CHAMBER, MineLayout.Spot.CHAMBER_B,
						(block ? "Block" : "Unblock") + " the B chamber", "B chamber");
					c.detail = "a cap (" + Math.min(DuoEngine.MAX_PAID_CAPS, p.caps + 1) + "/6)";
					out.add(c);
					chamberB = block ? 1 : 0;
					break;
				}
				case "teamcap":
				{
					DuoEngine.Player other = engine.players[1 - p.pid];
					if (p.caps >= DuoEngine.MAX_PAID_CAPS && (p.rocks == 0 || !other.active() || other.caps >= DuoEngine.MAX_PAID_CAPS))
					{
						break; // nothing for you to do at the chamber: on to the exit
					}
					// No rock and the chamber open: blocking it is your partner's; you unblock after.
					boolean waitForBlock = p.rocks == 0 && ((o.chamberStatus >> 1) & 1) == 0;
					Entry c = new Entry(CoachAction.CAP_CHAMBER, MineLayout.Spot.CHAMBER_B,
						waitForBlock ? "Unblock the B chamber once it's blocked" : "Cap the B chamber", "B chamber");
					c.detail = "end caps (" + p.caps + "/6 so far)" + (waitForBlock ? "; " + role(other.pid) + " blocks it" : "");
					out.add(c);
					break;
				}
				case "goto":
				{
					Entry b = new Entry(CoachAction.MINE_BOULDER, null, "Build the platforms to boulder 5", "B5");
					b.detail = "then mine it; your partner caps while it rolls in";
					out.add(b);
					node = st.s;
					break;
				}
				case "gob5":
					node = "B5";
					break;
				case "exit":
					out.add(leave());
					return out;
				case "teleport":
					out.add(new Entry(CoachAction.TELEPORT, null, "Teleport out", null));
					return out;
				default:
					break; // pause, condfix, endcap, out
			}
		}
		return out;
	}

	// Leaving because of a predicted blow-up: teleport (true) or walk out (false), decided once.
	private final Boolean[] teleportOut = new Boolean[2];
	// The walk out has to beat the predicted blow-up by this much (platforms may have gone, you may
	// not set off at once): walking time x 1.5 + 6 s.
	static final double WALK_OUT_FACTOR = 1.5;
	static final double WALK_OUT_SPARE = 6.0;

	/**
	 * Leaving for a predicted blow-up: teleport when the walk to the East stairs can't beat it with
	 * room to spare. Decided when the leave comes up (it only gets closer).
	 */
	private boolean teleportOut(DuoEngine.Player p)
	{
		if (teleportOut[p.pid] == null)
		{
			Integer d = engine.dNow;
			teleportOut[p.pid] = d != null && d - engine.t < engine.exitFrom(p) * WALK_OUT_FACTOR + WALK_OUT_SPARE;
			if (teleportOut[p.pid])
			{
				engine.note(role(p.pid) + " teleports: blow-up due at " + at(d) + ", the walk out takes "
					+ Math.round(engine.exitFrom(p)) + " s");
			}
		}
		return teleportOut[p.pid];
	}

	private Entry leave()
	{
		return new Entry(CoachAction.LEAVE, MineLayout.Spot.STAIRS_EAST, "Leave by the East stairs", "E stair");
	}

	private Entry check(int vent, boolean north, String when)
	{
		Entry e = new Entry(CoachAction.CHECK_VENT, MineLayout.Spot.vent(vent, north),
			"Check the " + VENT[vent] + " vent" + (when == null ? "" : " at " + when), VENT[vent] + " vent" + (north ? " N" : ""));
		return e;
	}

	/** Mining (or about to mine) at node: B1-B3 from your side. */
	private Entry mine(DuoEngine.Player p, String node, StrategyCoach.Observation o)
	{
		int n = Math.min(5, node.charAt(1) - '0');
		Entry e = new Entry(CoachAction.MINE_BOULDER, null, "Mine boulder " + n, place(node));
		if (node.endsWith("e"))
		{
			e.detail = "from the east side";
		}
		else if (n <= 3 && p.side == 'w' && n > 1)
		{
			e.detail = "from the west side";
		}
		// The East player's C/B run around 5:00: when to set off.
		Double depart = p == engine.cPrePlayer() ? engine.cPrecheckDepart() : null;
		if (depart != null && n == 4 && depart > engine.t)
		{
			String when = "leave for the C vent at " + at(depart);
			e.detail = e.detail == null ? when : e.detail + "; " + when;
		}
		return e;
	}

	/** Game clock time of a game second (0:00-10:00). */
	private static String at(double seconds)
	{
		int s = (int) Math.floor(seconds);
		return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
	}

	/** The route name (coach_paths.json) of an engine node. */
	static String place(String node)
	{
		switch (node)
		{
			case "W": return "start";
			case "E": return "E stair";
			case "B2": return "B2w";
			case "B3": return "B3w";
			case "Ach": return "A chamber";
			case "Bch": return "B chamber";
			case "Cch": return "C chamber";
			case "Ar": return "A rock";
			case "Br": return "B rock";
			case "Cr": return "C rock";
			case "Av": return "A vent";
			case "Bv": return "B vent";
			case "Cv": return "C vent";
			case "AvN": return "A vent N";
			case "BvN": return "B vent N";
			case "CvN": return "C vent N";
			default: return node; // B1, B4, B5, B1e, B2e, B3e
		}
	}

}
