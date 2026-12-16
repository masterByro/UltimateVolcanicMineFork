package com.ultimatevm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Replays the simulator's duo decisions (volcanicMine export_duo_snapshots.py): each record is the
 * game state before and after one decision; DuoEngine, loaded with the "before", must reach the
 * "after" - the same fix trips, cap pairs, C/B check run, B5 roll plan, end plan and leave times, and
 * each player's steps carried out the same way.
 */
public class DuoEngineReplayTest
{
	/** The snapshot's mine: its candidates (effective values, every chamber open, as the tracker works). */
	static final class SnapshotWorld implements DuoEngine.World
	{
		StrategyPredictor predictor;
		int chambers;
		int stability;

		@Override
		public StrategyPredictor predictor()
		{
			return predictor;
		}

		@Override
		public int chambers()
		{
			return chambers;
		}

		@Override
		public int stability()
		{
			return stability;
		}

		// Carrying out steps (_run_steps), as the simulator does: at once (a flip toggles the chamber).
		@Override
		public boolean check(DuoEngine.Player p, int vent)
		{
			return true;
		}

		@Override
		public boolean flip(DuoEngine.Player p, int vent, boolean target, String why)
		{
			chambers ^= 1 << vent;
			return true;
		}

		@Override
		public boolean takeRock(DuoEngine.Player p, int pile)
		{
			return true;
		}
	}

	/** The simulator's default duo strategy. */
	@Test
	public void decisionsMatchTheSimulator() throws Exception
	{
		replay("duo_snapshots.jsonl.gz", e -> { });
	}

	/**
	 * The settings the plugin plays (DuoCoach), against the simulator with the same ones:
	 * export_duo_snapshots.py --set b4_split=True --set b4_split_strict=True --set roll_hoard=3
	 * --set "fixers_b4='west'" --out .../duo_snapshots_user.jsonl.gz
	 */
	@Test
	public void pluginSettingsMatchTheSimulator() throws Exception
	{
		replay("duo_snapshots_user.jsonl.gz", DuoCoach::simulatorSettings);
	}

	private void replay(String resource, java.util.function.Consumer<DuoEngine> settings) throws Exception
	{
		InputStream raw = getClass().getResourceAsStream(resource);
		assertTrue(resource + " (volcanicMine export_duo_snapshots.py)", raw != null);
		Map<String, Object[]> cands = new HashMap<>();
		int records = 0;
		Map<String, Integer> byFn = new HashMap<>();
		List<String> mismatches = new ArrayList<>();
		try (BufferedReader in = new BufferedReader(new InputStreamReader(new GZIPInputStream(raw), StandardCharsets.UTF_8)))
		{
			String line;
			while ((line = in.readLine()) != null)
			{
				JsonObject r = new JsonParser().parse(line).getAsJsonObject();
				if (!r.has("fn"))
				{
					cands.put(r.get("cands").getAsString(), new Object[]{keys(r.get("keys").getAsString()), weights(r.get("w").getAsString())});
					continue;
				}
				records++;
				String fn = r.get("fn").getAsString();
				byFn.merge(fn, 1, Integer::sum);
				Object[] c = cands.get(r.get("cands").getAsString());
				JsonObject pre = r.getAsJsonObject("pre");
				SnapshotWorld world = new SnapshotWorld();
				DuoEngine e = load(pre, world);
				settings.accept(e);
				world.predictor = new StrategyPredictor((List<int[]>) c[0], (double[]) c[1], 0, world.stability,
					(int) Math.floor(e.t) + 1);
				switch (fn)
				{
					case "_on_update":
						e.onUpdate();
						break;
					case "_cap_decision":
						e.capDecision();
						break;
					case "_maybe_c_precheck":
						e.maybeCPrecheck();
						break;
					case "_maybe_h2_checks":
						e.maybeH2Checks();
						break;
					case "_boulder_broke":
						e.boulderBroke();
						break;
					case "_run_steps":
						e.runSteps(e.players[r.get("pid").getAsInt()]);
						break;
					case "_refresh_leave_times":
						e.refreshLeaveTimes();
						break;
					default:
						throw new AssertionError(fn);
				}
				String diff = diff("", r.getAsJsonObject("post"), save(e));
				if (diff != null)
				{
					mismatches.add(fn + " at " + pre.get("t") + ": " + diff);
				}
			}
		}
		System.out.println("Duo replay (" + resource + "): " + records + " decisions " + byFn + ", " + mismatches.size() + " differ");
		for (String m : mismatches.subList(0, Math.min(15, mismatches.size())))
		{
			System.out.println("  " + m);
		}
		assertTrue("no decisions replayed", records > 100);
		assertEquals("decisions differing from the simulator", 0, mismatches.size());
	}

	// ------------------------------------------------------------ loading

	static DuoEngine load(JsonObject s, SnapshotWorld world)
	{
		world.chambers = s.get("chambers").getAsInt();
		world.stability = s.get("stability").getAsInt();
		DuoEngine e = new DuoEngine(world);
		e.t = s.get("t").getAsDouble();
		e.boulder = s.get("boulder").getAsInt();
		e.boulderAt = s.get("boulder_at").getAsDouble();
		for (JsonElement v : s.getAsJsonArray("checked"))
		{
			e.checked.add(v.getAsString());
		}
		JsonArray rr = s.getAsJsonArray("rock_ready");
		for (int i = 0; i < 3; i++)
		{
			e.rockReady[i] = rr.get(i).getAsDouble();
		}
		for (Map.Entry<String, JsonElement> o : s.getAsJsonObject("cap_owner").entrySet())
		{
			e.capOwner.put(o.getKey(), o.getValue().getAsInt());
		}
		e.chamberFreeAt = s.get("chamber_free_at").getAsDouble();
		for (JsonElement a : s.getAsJsonArray("pending"))
		{
			e.pending.add(new DuoEngine.Act(a.getAsJsonArray().get(0).getAsDouble(), a.getAsJsonArray().get(1).getAsString()));
		}
		e.resetDone = s.get("reset_done").getAsBoolean();
		e.h2ChecksPending = s.get("h2_pending").getAsBoolean();
		e.cPre = s.get("c_pre").isJsonNull() ? null : s.get("c_pre").getAsBoolean();
		e.teleported = s.get("teleported").getAsBoolean();
		e.dNow = s.get("d_now").isJsonNull() ? null : s.get("d_now").getAsInt();
		e.roll0 = s.get("roll0").getAsDouble();
		JsonArray ps = s.getAsJsonArray("players");
		for (int i = 0; i < 2; i++)
		{
			JsonObject j = ps.get(i).getAsJsonObject();
			DuoEngine.Player p = e.players[i];
			p.node = j.get("node").getAsString();
			p.busyUntil = j.get("busy_until").getAsDouble();
			for (JsonElement st : j.getAsJsonArray("steps"))
			{
				p.steps.add(step(st.getAsJsonArray(), world.chambers));
			}
			p.mining = j.get("mining").getAsBoolean();
			p.caps = j.get("caps").getAsInt();
			p.rocks = j.get("rocks").getAsInt();
			p.outAt = j.get("out_at").isJsonNull() ? null : j.get("out_at").getAsDouble();
			p.exiting = j.get("exiting").getAsBoolean();
			p.leaveAt = j.get("leave_at").isJsonNull() ? null : j.get("leave_at").getAsDouble();
			p.side = j.get("side").getAsString().charAt(0);
			p.walkFrom = j.get("walk_from").isJsonNull() ? null : j.get("walk_from").getAsString();
			p.walkStart = j.get("walk_start").getAsDouble();
			JsonElement trip = j.get("trip");
			if (!trip.isJsonNull())
			{
				JsonObject tj = trip.getAsJsonObject();
				DuoEngine.Trip tr = new DuoEngine.Trip();
				if (tj.has("cap"))
				{
					tr.cap = true;
				}
				else
				{
					tr.start = tj.get("start").getAsDouble();
					tr.startNode = tj.get("start_node").getAsString();
					tr.stops = tj.get("stops").getAsString();
					tr.endNode = tj.get("end_node").getAsString();
					Map<String, Double> lands = new java.util.LinkedHashMap<>();
					for (Map.Entry<String, JsonElement> l : tj.getAsJsonObject("lands").entrySet())
					{
						lands.put(l.getKey(), l.getValue().getAsDouble());
					}
					tr.data = new DuoData.Trip(lands, tj.get("end").getAsDouble());
				}
				p.trip = tr;
			}
		}
		return e;
	}

	private static DuoEngine.Step step(JsonArray a, int chambers)
	{
		String kind = a.get(0).getAsString();
		switch (kind)
		{
			case "at":
			{
				String vent = a.get(3).getAsString();
				return DuoEngine.Step.at(a.get(1).getAsDouble(), a.get(2).getAsString(), vent,
					(chambers & DuoEngine.bit(vent)) == 0);
			}
			case "arrive_at":
				return DuoEngine.Step.arriveAt(a.get(1).getAsDouble(), a.get(2).getAsString());
			case "goto":
			{
				DuoEngine.Step st = DuoEngine.Step.of("goto", a.get(1).getAsString());
				st.n = a.get(2).getAsDouble();
				return st;
			}
			case "pause":
				return DuoEngine.Step.pause(a.get(1).getAsDouble());
			default:
				return a.size() > 1 ? DuoEngine.Step.of(kind, a.get(1).getAsString()) : new DuoEngine.Step(kind);
		}
	}

	// ------------------------------------------------------------ saving (the exporter's format)

	static JsonObject save(DuoEngine e)
	{
		JsonObject s = new JsonObject();
		s.addProperty("t", e.t);
		s.addProperty("boulder", e.boulder);
		s.addProperty("boulder_at", e.boulderAt);
		JsonArray checked = new JsonArray();
		e.checked.stream().sorted().forEach(checked::add);
		s.add("checked", checked);
		JsonArray rr = new JsonArray();
		for (double v : e.rockReady)
		{
			rr.add(v);
		}
		s.add("rock_ready", rr);
		JsonObject owners = new JsonObject();
		e.capOwner.forEach(owners::addProperty);
		s.add("cap_owner", owners);
		s.addProperty("chamber_free_at", e.chamberFreeAt);
		JsonArray pend = new JsonArray();
		for (DuoEngine.Act a : e.pending)
		{
			JsonArray x = new JsonArray();
			x.add(a.t);
			x.add(a.v);
			pend.add(x);
		}
		s.add("pending", pend);
		s.addProperty("reset_done", e.resetDone);
		s.addProperty("h2_pending", e.h2ChecksPending);
		s.add("c_pre", e.cPre == null ? JsonNull.INSTANCE : new JsonPrimitive(e.cPre));
		s.addProperty("teleported", e.teleported);
		s.add("d_now", e.dNow == null ? JsonNull.INSTANCE : new JsonPrimitive(e.dNow));
		s.addProperty("roll0", e.roll0);
		s.addProperty("stability", e.world.stability());
		s.addProperty("chambers", e.world.chambers());
		JsonArray ps = new JsonArray();
		for (DuoEngine.Player p : e.players)
		{
			JsonObject j = new JsonObject();
			j.addProperty("pid", p.pid);
			j.addProperty("node", p.node);
			j.addProperty("busy_until", p.busyUntil);
			JsonArray steps = new JsonArray();
			for (DuoEngine.Step st : p.steps)
			{
				steps.add(stepJson(st));
			}
			j.add("steps", steps);
			j.addProperty("mining", p.mining);
			j.addProperty("caps", p.caps);
			j.addProperty("rocks", p.rocks);
			j.add("out_at", p.outAt == null ? JsonNull.INSTANCE : new JsonPrimitive(p.outAt));
			j.addProperty("exiting", p.exiting);
			j.add("leave_at", p.leaveAt == null ? JsonNull.INSTANCE : new JsonPrimitive(p.leaveAt));
			j.addProperty("side", String.valueOf(p.side));
			j.add("walk_from", p.walkFrom == null ? JsonNull.INSTANCE : new JsonPrimitive(p.walkFrom));
			j.addProperty("walk_start", p.walkStart);
			if (p.trip == null)
			{
				j.add("trip", JsonNull.INSTANCE);
			}
			else if (p.trip.cap)
			{
				JsonObject tj = new JsonObject();
				tj.addProperty("cap", true);
				j.add("trip", tj);
			}
			else
			{
				JsonObject tj = new JsonObject();
				tj.addProperty("start", p.trip.start);
				tj.addProperty("start_node", p.trip.startNode);
				tj.addProperty("stops", p.trip.stops);
				JsonObject lands = new JsonObject();
				p.trip.data.lands.forEach(lands::addProperty);
				tj.add("lands", lands);
				tj.addProperty("end", p.trip.data.end);
				tj.addProperty("end_node", p.trip.endNode);
				j.add("trip", tj);
			}
			ps.add(j);
		}
		s.add("players", ps);
		return s;
	}

	private static JsonArray stepJson(DuoEngine.Step st)
	{
		JsonArray a = new JsonArray();
		a.add(st.kind);
		switch (st.kind)
		{
			case "at":
				a.add(st.t);
				a.add(st.what);
				a.add(st.s);
				break;
			case "arrive_at":
				a.add(st.t);
				a.add(st.s);
				break;
			case "goto":
				a.add(st.s);
				a.add(st.n);
				break;
			case "pause":
				a.add(st.n);
				break;
			default:
				if (st.s != null)
				{
					a.add(st.s);
				}
		}
		return a;
	}

	/** The first difference between two JSON values (numbers to 1e-6), or null. */
	static String diff(String path, JsonElement want, JsonElement got)
	{
		if (want.isJsonNull() || got.isJsonNull())
		{
			return want.isJsonNull() && got.isJsonNull() ? null : path + ": " + want + " vs " + got;
		}
		if (want.isJsonPrimitive() && got.isJsonPrimitive())
		{
			JsonPrimitive w = want.getAsJsonPrimitive();
			JsonPrimitive g = got.getAsJsonPrimitive();
			if (w.isNumber() && g.isNumber())
			{
				return Math.abs(w.getAsDouble() - g.getAsDouble()) <= 1e-6 ? null : path + ": " + w + " vs " + g;
			}
			return w.equals(g) ? null : path + ": " + w + " vs " + g;
		}
		if (want.isJsonArray() && got.isJsonArray())
		{
			JsonArray w = want.getAsJsonArray();
			JsonArray g = got.getAsJsonArray();
			if (w.size() != g.size())
			{
				return path + ": " + w + " vs " + g;
			}
			for (int i = 0; i < w.size(); i++)
			{
				String d = diff(path + "[" + i + "]", w.get(i), g.get(i));
				if (d != null)
				{
					return d;
				}
			}
			return null;
		}
		if (want.isJsonObject() && got.isJsonObject())
		{
			for (Map.Entry<String, JsonElement> en : want.getAsJsonObject().entrySet())
			{
				JsonElement g = got.getAsJsonObject().get(en.getKey());
				if (g == null)
				{
					return path + "." + en.getKey() + ": missing";
				}
				String d = diff(path + "." + en.getKey(), en.getValue(), g);
				if (d != null)
				{
					return d;
				}
			}
			return null;
		}
		return path + ": " + want + " vs " + got;
	}

	// ------------------------------------------------------------ candidates

	private static byte[] gunzip(String b64) throws java.io.IOException
	{
		try (InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(Base64.getDecoder().decode(b64))))
		{
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buf = new byte[1 << 16];
			int n;
			while ((n = in.read(buf)) > 0)
			{
				out.write(buf, 0, n);
			}
			return out.toByteArray();
		}
	}

	private static List<int[]> keys(String b64) throws java.io.IOException
	{
		ByteBuffer b = ByteBuffer.wrap(gunzip(b64)).order(ByteOrder.LITTLE_ENDIAN);
		List<int[]> out = new ArrayList<>();
		while (b.remaining() >= 4)
		{
			int k = b.getInt();
			out.add(new int[]{k / (101 * 101), (k / 101) % 101, k % 101});
		}
		return out;
	}

	private static double[] weights(String b64) throws java.io.IOException
	{
		ByteBuffer b = ByteBuffer.wrap(gunzip(b64)).order(ByteOrder.LITTLE_ENDIAN);
		double[] out = new double[b.remaining() / 8];
		for (int i = 0; i < out.length; i++)
		{
			out[i] = b.getDouble();
		}
		return out;
	}
}
