package battleship.players;

import battleship.belief.BeliefState;
import battleship.belief.Result;
import battleship.engine.Action;
import battleship.engine.Board;
import battleship.engine.Config;
import battleship.engine.GameView;
import battleship.engine.Placement;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * YOUR AI. This is the only file you must complete. Your whole AI must be contained in this class: you may add
 * fields, methods and nested classes to it, but no other class outside it. A new AI object is created for each
 * game.
 *
 * <h3>Overview</h3>
 * <b>Attack (step 1)</b>: AND-OR search on belief states, with iterative deepening under a time budget.
 * <ul>
 *   <li>OR node = a belief state where I choose an attack: the value is the MAX over the attacks.</li>
 *   <li>AND node = the percepts of an attack (RESULT): the value is the EXPECTATION over the percepts, weighted by
 *       their probabilities (this is an "expectimax": there is no MIN node, the opponent never acts on my belief
 *       state; his turn only appears as the PREDICT step applied to each belief state of the search).</li>
 *   <li>Leaves: a heuristic estimating the number of turns I still need to win (see {@link #leafValue}).</li>
 * </ul>
 * <b>Defence (step 2)</b>: among the silent moves of {@code getMoves}, keep the one that minimises the exposure of
 * my boats to what the opponent believes (see {@link #chooseMove}). The initial placement also avoids the squares
 * the opponent finds most likely (see {@link #placeBoats}).
 */
public final class AI {

    // ------------------------------------------------------------------------------------------ parameters

    /** Total thinking budget for one action (ns). The hard limit of the project is 5 s. */
    private static final long BUDGET_NS = 2_000_000_000L;
    /** Above this number of states, the belief state is "huge": only a restricted set of attacks is evaluated. */
    private static final double HUGE_STATES = 1.5e6;
    /** Above this number of states, no search deeper than one ply is attempted (too slow). */
    private static final double DEEP_STATES = 4e5;
    /** Number of fire attacks (best by probability) evaluated at the root when the belief state is huge. */
    private static final int HUGE_FIRES = 6;
    /** Number of attacks expanded at the root / inside the tree for depth >= 2 (the best ones at depth 1). */
    private static final int K_ROOT = 10, K_INNER = 4;
    /** Percepts with a smaller probability are not expanded: they are valued with the leaf heuristic. */
    private static final double P_MIN = 0.005;
    /** Penalty (in turns) per remaining ply for a percept valued by the leaf heuristic only (see expand). */
    private static final double PRUNE_PENALTY = 0.6;
    private static final int MAX_DEPTH = 3;
    /** Leaf heuristic: bits of information (log2 of the number of states) removed per turn. */
    private static final double GAMMA = 4.0;
    /** Defence parameters. */
    private static final double MOVE_BETA = 5.0;
    /** Number of placement samples to evaluate. */
    private static final int PLACEMENT_SAMPLES = 400;

    /** Number of boat squares to hit to sink everything: 4 + 3 + 2 + 2. */
    private static final int BOAT_SQUARES = 11;

    private final Random rnd = new Random();
    private long deadline;

    private static final class TimeUp extends RuntimeException {
        private static final long serialVersionUID = 1L;
        TimeUp() { super(null, null, false, false); }
    }

    // ------------------------------------------------------------------------------------------ placement

    /**
     * Chooses where to place your boats at the beginning of a game (your fleet and your sonar boat).
     * Among a few hundred random placements we keep one of the best according to a simple score: the squares the
     * opponent finds most likely at the start (centre squares are covered by more positions of the boats) are
     * avoided, boats touching each other are penalised (a single sonar would reveal them together), and the
     * boats must be able to move. A random choice among the best ones keeps the placement unpredictable.
     */
    public Placement placeBoats(Config cfg, Random rnd) {
        double[][] p = BeliefState.initial(cfg).getBoatProbabilities();
        List<Placement> pool = new ArrayList<>();
        List<Double> costs = new ArrayList<>();
        for (int k = 0; k < PLACEMENT_SAMPLES; k++) {
            Placement pl = Placement.random(cfg, rnd);
            Board b = Board.fromPlacement(cfg, pl);
            int mobility = 0;
            double cost = 0;
            for (int i = 0; i < b.boatCount(); i++) {
                for (int d = -1; d <= 1; d += 2) if (b.canMove(i, d)) mobility++;
                for (int j = 0; j < b.boat(i).length(); j++) {
                    int r = b.boat(i).cellRow(j), c = b.boat(i).cellCol(j);
                    cost += p[r][c];
                    for (int dr = -1; dr <= 1; dr++)
                        for (int dc = -1; dc <= 1; dc++) {
                            if ((dr == 0 && dc == 0) || !b.inside(r + dr, c + dc)) continue; // skip the boat's own square and out-of-board squares
                            if (b.shipAt(r + dr, c + dc) != null && b.shipAt(r + dr, c + dc) != b.boat(i)) cost += 0.15; // boats touching each other are penalised
                        }
                }
            }
            if (mobility < 4) continue;
            pool.add(pl);
            costs.add(cost);
        }
        if (pool.isEmpty()) return Placement.random(cfg, rnd);
        Integer[] idx = new Integer[pool.size()];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        Arrays.sort(idx, (x, y) -> Double.compare(costs.get(x), costs.get(y)));
        int top = Math.max(1, idx.length / 10); // keep the best 10% of the placements
        return pool.get(idx[rnd.nextInt(top)]);
    }

    // ------------------------------------------------------------------------------------------ main entry

    /**
     * Chooses your next action: an optional silent move of one of your boats, and an attack (FIRE or SONAR).
     *
     * @param view your grid (view.myBoard, to choose your silent move with getMoves) and the number of actions left before the limit (view.actionsLeft())
     * @param beliefState your belief state about the opponent's grid: all the states of his grid compatible with what you have observed so far
     * @param opponentBeliefState the opponent's belief state about YOUR grid: what he may know about it
     * @return the action to play: an attack (e.g. one of beliefState.getAttacks()), or one of the actions returned by view.myBoard.getMoves(attack) to add a silent move
     */
    public Action findNextMove(GameView view, BeliefState beliefState, BeliefState opponentBeliefState) {
        long start = System.nanoTime();
        Action attack = chooseAttack(view, beliefState, start);
        try {
            return chooseMove(view, attack, opponentBeliefState);
        } catch (RuntimeException e) {
            return attack;
        }
    }

    // ------------------------------------------------------------------------------------------ step 1: attack

    /** Iterative deepening AND-OR search; returns the best attack found within the time budget. */
    private Action chooseAttack(GameView view, BeliefState b, long start) {
        deadline = start + BUDGET_NS;
        if (b.getNbrOfStates() <= 0) return fallbackAttack(view, b);    // secure fallback if the belief state is empty (should not happen)

        List<Action> cand = candidates(b);
        int hits = hitsOf(b);
        // ---- depth 1: every candidate, evaluated with the fast RESULT
        double[] v = new double[cand.size()];
        Arrays.fill(v, Double.NEGATIVE_INFINITY);
        int best = -1;
        try {
            for (int i = 0; i < cand.size(); i++) {
                checkTime();
                v[i] = attackValueFast(b, cand.get(i), hits);
                if (best < 0 || v[i] > v[best]) best = i;
            }
        } catch (TimeUp e) {
            // keep what has been evaluated
        }
        if (best < 0) return fallbackAttack(view, b);
        Action bestAction = cand.get(best);

        // ---- deeper searches, only if the belief state is small enough
        if (b.getNbrOfStates() <= DEEP_STATES) {
            Integer[] order = order(v);
            for (int depth = 2; depth <= MAX_DEPTH; depth++) {
                try {
                    double[] vd = new double[cand.size()];
                    Arrays.fill(vd, Double.NEGATIVE_INFINITY); 
                    int bestIdx = -1;
                    int k = Math.min(K_ROOT, cand.size());  // only the best K_ROOT (10 or less) candidates are expanded at the root
                    for (int r = 0; r < k; r++) {
                        int i = order[r];
                        checkTime();
                        vd[i] = expand(b, cand.get(i), depth, hits);
                        if (bestIdx < 0 || vd[i] > vd[bestIdx]) bestIdx = i;
                    }
                    bestAction = cand.get(bestIdx);
                    // the next iteration explores first the candidates that looked best at this depth
                    order = order(vd);
                } catch (TimeUp e) {
                    break;
                }
            }
        }
        return bestAction;
    }

    /** The attacks examined at the root: all of them, unless the belief state is huge (then: all the sonars and a few rockets). */
    private List<Action> candidates(BeliefState b) {
        List<Action> all = b.getAttacks();
        if (b.getNbrOfStates() <= HUGE_STATES) return all;
        double[][] p = b.getIntactBoatProbabilities();
        List<Action> fires = new ArrayList<>(), res = new ArrayList<>();
        for (Action a : all) {
            if (a.type == Action.Type.SONAR) res.add(a);
            else fires.add(a);
        }
        fires.sort((x, y) -> Double.compare(p[y.row][y.col], p[x.row][x.col])); // decreasing order of probability to hit a boat square
        res.addAll(fires.subList(0, Math.min(HUGE_FIRES, fires.size())));   // only the best HUGE_FIRES rockets are kept
        return res;
    }

    private void checkTime() {
        if (System.nanoTime() > deadline) throw new TimeUp();
    }

    /** Indices sorted by decreasing value. */
    private static Integer[] order(double[] v) {
        Integer[] idx = new Integer[v.length];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        Arrays.sort(idx, (x, y) -> Double.compare(v[y], v[x]));
        return idx;
    }

    /**
     * OR node: value of belief state b (already PREDICTed) when `depth` more attacks can be played:
     * max over the attacks of the value of the AND node. The attacks are first ranked with the one-ply value
     * (fast RESULT); only the best K_INNER are expanded further.
     */
    private double or(BeliefState b, int depth) {
        if (b.isWon()) return 0;
        if (b.getNbrOfStates() <= 0) return leafValue(hitsOf(b), 1);
        List<Action> attacks = b.getAttacks();
        int hits = hitsOf(b);
        double[] v = new double[attacks.size()];
        for (int i = 0; i < v.length; i++) {
            checkTime();
            v[i] = attackValueFast(b, attacks.get(i), hits);
        }
        if (depth <= 1) return max(v);
        Integer[] order = order(v);
        double best = Double.NEGATIVE_INFINITY;
        int k = Math.min(K_INNER, v.length);
        for (int r = 0; r < k; r++) {
            checkTime();
            best = Math.max(best, expand(b, attacks.get(order[r]), depth, hits));
        }
        return best;
    }

    /**
     * AND node: value of attack a from b with `depth` attacks left (this one included): one turn is spent, then
     * the expectation, over the percepts, of the value of the resulting belief state after the opponent's turn
     * (PREDICT). Improbable percepts are valued directly by the leaf heuristic.
     */
    private double expand(BeliefState b, Action a, int depth, int hits) {
        Result r = b.extendsBeliefState(a);
        int score = b.getScore();
        double val = -1;
        for (int i = 0; i < r.size(); i++) {
            double p = r.getProbability(i);
            if (r.isWon(i)) continue; // value 0
            if (p < P_MIN || depth <= 1) {
                // not expanded: valued by the leaf heuristic, minus the turns the expanded branches would spend
                val += p * (leaf(r, i, score, hits) - PRUNE_PENALTY * (depth - 1));
                continue;
            }
            checkTime();
            val += p * or(r.getBeliefState(i).predict(), depth - 1);
        }
        return val;
    }

    /** One-ply value of an attack: -1 turn, plus the expected leaf value over its percepts (fast RESULT). */
    private double attackValueFast(BeliefState b, Action a, int hits) {
        Result r = b.extendsBeliefStateFast(a);
        int score = b.getScore();
        double val = -1;
        for (int i = 0; i < r.size(); i++) val += r.getProbability(i) * leaf(r, i, score, hits);
        return val;
    }

    /** Number of squares of enemy boats that my rockets have hit in this belief state. */
    private static int hitsOf(BeliefState b) {
        int n = 0;
        for (int r = 0; r < 7; r++)
            for (int c = 0; c < 7; c++) if (b.isHit(r, c)) n++;
        return n;
    }

    private static double max(double[] v) {
        double m = Double.NEGATIVE_INFINITY;
        for (double x : v) m = Math.max(m, x);
        return m;
    }

    // ------------------------------------------------------------------------------------------ evaluation

    /**
     * Leaf value of percept i of a RESULT. A score increase means that a boat square has just been hit (possibly
     * with a sinking bonus on top), so the number of hit squares is the parent's plus one.
     */
    private static double leaf(Result r, int i, int parentScore, int parentHits) {
        if (r.isWon(i)) return 0;
        int hits = parentHits + (r.getScore(i) > parentScore ? 1 : 0);
        return leafValue(hits, r.getNbrOfStates(i));
    }

    /**
     * Heuristic value of a belief state = minus the estimated number of turns left to win:
     * <ul>
     *   <li>BOAT_SQUARES - hits: the enemy squares still to hit (one rocket each, at least);</li>
     *   <li>log2(number of states) / GAMMA: the uncertainty left on the enemy grid, to be removed at about GAMMA
     *       bits per turn (the squares to hit also have to be found).</li>
     * </ul>
     * A won belief state is worth 0 (the best value).
     */
    private static double leafValue(int hits, double nStates) {
        double bits = Math.log(Math.max(nStates, 1)) / Math.log(2);
        return -((BOAT_SQUARES - hits) + bits / GAMMA);
    }

    private Action fallbackAttack(GameView view, BeliefState b) {
        List<Action> all = b.getAttacks();
        for (int tries = 0; tries < 200; tries++) {
            Action a = all.get(rnd.nextInt(all.size()));
            if (a.type == Action.Type.FIRE && !b.isHit(a.row, a.col)) return a;
        }
        return Action.fire(rnd.nextInt(7), rnd.nextInt(7));
    }

    // ------------------------------------------------------------------------------------------ step 2: defence

    /**
     * Chooses the silent move (or no move) that goes with the attack. The opponent will act on his belief state
     * after PREDICT: for each square, the probability he gives to an undamaged boat part of mine
     * (getIntactBoatProbabilities). He is likely to fire where this is highest, so for every possible move we
     * compute the expected "heat" of my undamaged squares: sum over my undamaged squares of the softmax weight of
     * the square (weight ~ exp(BETA * probability)). We play the move with the smallest heat; the move is only
     * played if it improves on not moving.
     */
    private Action chooseMove(GameView view, Action attack, BeliefState opp) {
        List<Action> moves = view.myBoard.getMoves(attack);
        if (moves.size() <= 1) return attack;
        double[][] p = opp.predict().getIntactBoatProbabilities();
        double z = 0;
        double[][] w = new double[7][7];
        for (int r = 0; r < 7; r++)
            for (int c = 0; c < 7; c++) {
                w[r][c] = Math.exp(MOVE_BETA * p[r][c]);
                z += w[r][c];
            }
        double bestCost = Double.POSITIVE_INFINITY;
        Action best = attack;
        double base = Double.NaN;
        for (Action m : moves) {
            Board b2 = view.myBoard.afterMove(m);
            double cost = 0;
            for (int i = 0; i < b2.boatCount(); i++) {
                if (b2.boat(i).isSunk()) continue;
                for (int j = 0; j < b2.boat(i).length(); j++) {
                    if (b2.boat(i).isDamaged(j)) continue;
                    cost += w[b2.boat(i).cellRow(j)][b2.boat(i).cellCol(j)] / z;
                }
            }
            if (Double.isNaN(base)) base = cost;
            if (cost < bestCost - 1e-12) { bestCost = cost; best = m; }
        }
        return bestCost < base ? best : attack;
    }
}