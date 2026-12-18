package com.ultimatevm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;

/**
 * The routes between the places the coach sends the player (coach_paths.json): fixed routes, set from
 * the map and from walks of the mine, that never change with play. Tiles are offsets from the West
 * staircase, each with whether it's lava (a platform to build).
 */
@Slf4j
final class CoachPaths
{
	/** Each leg's routes, one per start spot: {dx, dy, lava (1/0), stood on (1/0)} per tile. */
	private final Map<String, java.util.List<int[][]>> routes;
	/** The set routes (walked or set by hand): drawn from anywhere near their start, before any other. */
	private final java.util.Set<int[][]> set;
	/** Routes for the first half only (before 5:00), e.g. after fixing C from the south at the start. */
	private final java.util.Set<int[][]> firstHalfOnly = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

	private CoachPaths(Map<String, java.util.List<int[][]>> routes, java.util.Set<int[][]> set)
	{
		this.routes = routes;
		this.set = set;
	}

	// Each route's time in ticks (by identity), for choosing between staircases.
	private final Map<int[][], Double> ticks = new java.util.IdentityHashMap<>();

	/** A route's walking time in ticks, or the most possible if unknown. */
	double ticks(int[][] route)
	{
		Double t = route == null ? null : ticks.get(route);
		return t == null ? Double.MAX_VALUE : t;
	}

	/** Within this many tiles of a set route's start, it's drawn. */
	static final int SET_ROUTE_START_TILES = 3;

	/**
	 * The route to draw from one place to another, for a player standing at (dx, dy) from the West
	 * stairs: the set route starting there if there is one, otherwise whichever route starts nearest to
	 * you (equal starts: the first in the file). Null if there's no route.
	 */
	int[][] route(String from, String to, int dx, int dy)
	{
		return route(from, to, dx, dy, false);
	}

	/** As {@link #route(String, String, int, int)}, with the first half's own routes before 5:00. */
	int[][] route(String from, String to, int dx, int dy, boolean firstHalf)
	{
		if (from == null || to == null || from.equals(to))
		{
			return null;
		}
		java.util.List<int[][]> leg = routes.getOrDefault(from + "|" + to, Collections.emptyList());
		if (!firstHalf && !firstHalfOnly.isEmpty())
		{
			leg = new java.util.ArrayList<>(leg);
			leg.removeIf(firstHalfOnly::contains);
		}
		int[][] best = nearest(leg, dx, dy, true);
		if (best != null && startDistance(best, dx, dy) <= SET_ROUTE_START_TILES)
		{
			return best;
		}
		return nearest(leg, dx, dy, false);
	}

	private int[][] nearest(java.util.List<int[][]> leg, int dx, int dy, boolean setOnly)
	{
		int[][] best = null;
		int bestDistance = Integer.MAX_VALUE;
		for (int[][] route : leg)
		{
			if (setOnly && !set.contains(route))
			{
				continue;
			}
			int d = startDistance(route, dx, dy);
			if (d < bestDistance)
			{
				best = route;
				bestDistance = d;
			}
		}
		return best;
	}

	private static int startDistance(int[][] route, int dx, int dy)
	{
		return route.length == 0 ? Integer.MAX_VALUE : Math.max(Math.abs(route[0][0] - dx), Math.abs(route[0][1] - dy));
	}

	static CoachPaths load()
	{
		try (InputStream in = CoachPaths.class.getResourceAsStream("coach_paths.json"))
		{
			if (in == null)
			{
				log.warn("UVM Coach: coach_paths.json missing");
				return new CoachPaths(Collections.emptyMap(), Collections.emptySet());
			}
			JsonObject root = new JsonParser().parse(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
			Map<String, java.util.List<int[][]>> routes = new HashMap<>();
			java.util.Set<int[][]> set = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
			CoachPaths paths = new CoachPaths(routes, set);
			for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("routes").entrySet())
			{
				java.util.List<int[][]> leg = new java.util.ArrayList<>();
				for (JsonElement v : e.getValue().getAsJsonArray())
				{
					JsonObject route = v.getAsJsonObject();
					int[][] tiles = tiles(route);
					if (route.has("ticks"))
					{
						paths.ticks.put(tiles, route.get("ticks").getAsDouble());
					}
					if (route.has("set") && route.get("set").getAsInt() == 1)
					{
						set.add(tiles);
					}
					if (route.has("half") && route.get("half").getAsInt() == 1)
					{
						paths.firstHalfOnly.add(tiles);
					}
					leg.add(tiles);
				}
				routes.put(e.getKey(), leg);
			}
			return paths;
		}
		catch (Exception e)
		{
			log.warn("UVM Coach: could not read coach_paths.json", e);
			return new CoachPaths(Collections.emptyMap(), Collections.emptySet());
		}
	}

	/**
	 * The tiles the player actually stands on (tile[3] = 1): as given for a walked route, otherwise every
	 * second land tile (running covers 2 a tick), every lava tile (each platform is stepped onto) and
	 * the last tile.
	 */
	static void markStoodOn(int[][] route)
	{
		boolean given = route.length > 0 && route[0][3] >= 0;
		if (given)
		{
			route[route.length - 1][3] = 1;
			return;
		}
		int sinceStood = 0;
		for (int i = 0; i < route.length; i++)
		{
			boolean lava = route[i][2] == 1;
			boolean last = i == route.length - 1;
			boolean stand = i > 0 && (lava || last || sinceStood >= 1);
			route[i][3] = stand ? 1 : 0;
			// You start on the first tile: it counts as stood on (just not drawn).
			sinceStood = stand || i == 0 ? 0 : sinceStood + 1;
		}
	}

	/** The leg's first route (any one, for checking a leg has a route), or null. */
	int[][] route(String from, String to)
	{
		if (from == null || to == null || from.equals(to))
		{
			return null;
		}
		java.util.List<int[][]> leg = routes.get(from + "|" + to);
		return leg == null || leg.isEmpty() ? null : leg.get(0);
	}

	private static int[][] tiles(JsonObject route)
	{
		JsonArray tiles = route.getAsJsonArray("tiles");
		int[][] out = new int[tiles.size()][];
		for (int i = 0; i < out.length; i++)
		{
			JsonArray t = tiles.get(i).getAsJsonArray();
			out[i] = new int[]{t.get(0).getAsInt(), t.get(1).getAsInt(), t.get(2).getAsInt(), t.size() > 3 ? t.get(3).getAsInt() : -1};
		}
		markStoodOn(out);
		return out;
	}

	int size()
	{
		return routes.size();
	}
}
