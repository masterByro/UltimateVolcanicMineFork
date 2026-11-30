package com.ultimatevm;

import java.util.List;

/** A strategy coach the plugin drives each tick: the solo one or a duo role. */
interface Coach
{
	/** In the lobby: which staircase to go down. */
	StrategyCoach.Instruction lobbyInstruction();

	StrategyCoach.Instruction update(StrategyCoach.Observation o);

	/** A boulder (1-5) has just broken. */
	void onBoulderBroken(int number, StrategyCoach.Observation o);

	/** A player left early: the mine stays scaled to the starting team. */
	void onMineScaled();

	void reset();

	/** Decisions and events since last time (for the chat and the trace). */
	List<String> takeLog();

	List<String> debugLines();

	int getBouldersBroken();

	void setTrace(StrategyCoach.TraceSink trace);

	/** Heavy work goes here (null: done at once, on the caller's thread). */
	void setBackground(java.util.concurrent.Executor background);

	/** Background work under way. */
	boolean isWorking();

	/** For the trace header: "solo", "duo-west" or "duo-east". */
	String kind();
}
