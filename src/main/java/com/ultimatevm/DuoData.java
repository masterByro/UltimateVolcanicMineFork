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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The duo strategy's travel data, from the simulator (volcanicMine map/duo_trips.json,
 * map/duo_legs.json, output/duo_reset_risk.json): walking times between the places the two players
 * use, round trips from a boulder with the times their checks and fixes land, and the chance the
 * mine blows up soon after the 5:00 reset for each stability it starts the second half with.
 */
final class DuoData
{
	/** A trip from a boulder: the tick (from the start) each check ("Av") or fix ("A") lands, and its end. */
	static final class Trip
	{
		final Map<String, Double> lands;
		final double end;

		Trip(Map<String, Double> lands, double end)
		{
			this.lands = lands;
			this.end = end;
		}
	}

	static final String[] STAGES = {"h1", "b2", "b3", "b4", "b5"};

	// Measured one-way times (ticks): the simulator's times.txt legs, over the map model's.
	private static final Map<String, Integer> MEASURED = new HashMap<>();

	static
	{
		Object[][] m = {
			{"W", "B1", 20}, {"W", "Av", 31}, {"Av", "Bv", 19}, {"Bv", "B1", 3}, {"W", "Bv", 27},
			{"B1", "B2", 15}, {"B2", "B3", 18}, {"B3", "B4", 25}, {"B4", "B5", 26},
			{"B4", "BvN", 23}, {"B4", "CvN", 20}, {"BvN", "B5", 11}, {"BvN", "CvN", 12}, {"CvN", "BvN", 14},
			{"CvN", "Bch", 13}, {"BvN", "Bch", 14}, {"Bch", "Cch", 28}, {"Bch", "B5", 22}, {"B5", "E", 29},
			{"B4", "Br", 2}, {"Br", "Bch", 1}, {"Bch", "Br", 1}, {"B3", "Br", 20}, {"Br", "B4", 4}, {"Bch", "B4", 3},
			{"Bch", "E", 6}, {"B4", "E", 6}, {"B5", "Br", 26}, {"Br", "E", 5},
			{"B1e", "B2e", 15}, {"B2e", "B3e", 14}, {"B3e", "B4", 26}, {"B3e", "Br", 9},
		};
		for (Object[] row : m)
		{
			MEASURED.put(row[0] + ">" + row[1], (Integer) row[2]);
		}
	}

	final Map<String, Trip> trips;
	private final Map<String, Map<String, Double>> legs;
	final Map<Integer, double[]> resetRisk;

	private DuoData(Map<String, Trip> trips, Map<String, Map<String, Double>> legs, Map<Integer, double[]> resetRisk)
	{
		this.trips = trips;
		this.legs = legs;
		this.resetRisk = resetRisk;
	}

	private static DuoData loaded;

	static synchronized DuoData get()
	{
		if (loaded == null)
		{
			loaded = load();
		}
		return loaded;
	}

	/** One-way walking ticks from a to b while boulder i (0 = B1) is the current one. */
	double leg(String a, String b, int boulder)
	{
		if (a.equals(b))
		{
			return 0;
		}
		Integer measured = MEASURED.get(a + ">" + b);
		if (measured != null)
		{
			return measured;
		}
		Double t = legs.get(STAGES[Math.min(boulder, 4)]).get(a + ">" + b);
		if (t == null)
		{
			throw new IllegalArgumentException("no leg " + a + " > " + b);
		}
		return t;
	}

	private static DuoData load()
	{
		Map<String, Trip> trips = new LinkedHashMap<>();
		for (Map.Entry<String, JsonElement> e : read("duo/duo_trips.json").entrySet())
		{
			JsonObject o = e.getValue().getAsJsonObject();
			Map<String, Double> lands = new LinkedHashMap<>();
			for (Map.Entry<String, JsonElement> l : o.getAsJsonObject("lands").entrySet())
			{
				lands.put(l.getKey(), l.getValue().getAsDouble());
			}
			trips.put(e.getKey(), new Trip(lands, o.get("end").getAsDouble()));
		}
		Map<String, Map<String, Double>> legs = new HashMap<>();
		for (Map.Entry<String, JsonElement> stage : read("duo/duo_legs.json").entrySet())
		{
			Map<String, Double> m = new HashMap<>();
			for (Map.Entry<String, JsonElement> l : stage.getValue().getAsJsonObject().entrySet())
			{
				m.put(l.getKey(), l.getValue().getAsDouble());
			}
			legs.put(stage.getKey(), m);
		}
		Map<Integer, double[]> risk = new java.util.TreeMap<>();
		for (Map.Entry<String, JsonElement> e : read("duo/duo_reset_risk.json").entrySet())
		{
			JsonArray a = e.getValue().getAsJsonArray();
			double[] row = new double[a.size()];
			for (int i = 0; i < row.length; i++)
			{
				row[i] = a.get(i).getAsDouble();
			}
			risk.put(Integer.parseInt(e.getKey()), row);
		}
		return new DuoData(Collections.unmodifiableMap(trips), legs, risk);
	}

	private static JsonObject read(String name)
	{
		try (InputStream in = DuoData.class.getResourceAsStream(name))
		{
			if (in == null)
			{
				throw new IllegalStateException("missing resource " + name);
			}
			return new JsonParser().parse(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
		}
		catch (java.io.IOException e)
		{
			throw new java.io.UncheckedIOException(e);
		}
	}
}
