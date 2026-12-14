package battleship.players;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import battleship.belief.BeliefState;
import battleship.belief.Result;
import battleship.engine.Action;
import battleship.engine.Board;
import battleship.engine.Config;
import battleship.engine.GameView;
import battleship.engine.Placement;
import battleship.engine.Ship;

/**
 * ============================================================================
 * SONAR BATTLESHIP AI — ARCHITECTURE & STRATEGY OVERVIEW
 * ============================================================================
 *
 * 1. CORE SEARCH ENGINE: Iterative Stack-Based Expectimax (AND-OR Tree)
 *    - Models the partially observable, stochastic game as an AND-OR tree:
 *        * OR Nodes (`OrNode`): Choose our attack (FIRE or SONAR) maximizing
 *          expected value.
 *        * CHANCE Nodes (`ChanceNode`): Compute the expectation over all
 *          possible percepts returned by an attack, weighted by their exact
 *          belief-state probability.
 *    - Implemented iteratively with an explicit `ArrayDeque<SearchNode>` stack
 *      (no recursion) and bottom-up `onChildFinished()` propagation, allowing
 *      immediate exit when `searchDeadline` expires.
 *    - Simulates opponent silent movement between plies via `BeliefState.predict()`.
 *    - Uses `extendsBeliefStateFast()` at leaf depth 1 and inside internal
 *      `OrNode` ranking to avoid constructing full `BeliefState` objects.
 *
 * 2. PRUNING, ACTION FILTERING & MOVE ORDERING
 *    - Lossless Star-1 Pruning: Since every non-win value is <= 0.0 and winning
 *      is 0.0 (`V_MAX = 0.0`), a `ChanceNode` stops as soon as its running sum
 *      drops to or below its parent `OrNode`'s best sibling value (`alpha`).
 *    - Descending Percept Ordering: Percepts at depth > 1 are sorted from most
 *      to least probable so Star-1 pruning triggers as early as possible.
 *    - Rare-Percept Cutoff (`P_MIN = 0.005`): Percepts with probability < 0.005
 *      are evaluated directly as leaves minus `-PRUNE_PENALTY * (depth - 1)`
 *      (`0.6`) so multi-outcome sonars are not undervalued against rockets.
 *    - Action Filtering (`filterUsableActions`): Drops already-hit squares,
 *      zero-probability rockets (when `states <= 5,000`), useless edge/corner
 *      sonars (rows/cols 0 and 6), and repeated attacks from identical states
 *      (`playedFromState`, bounded to 512 entries and reset on each new sink).
 *    - Fast-Eval Shortlisting & Sonar Quota (`shortlistWithSonarQuota`):
 *      Internal `OrNode`s rank all usable attacks with 1-ply `attackValueFast()`
 *      and keep the top `K_INNER = 4` (preserving up to `MIN_INNER_SONARS = 2`
 *      sonars when uncertainty is high). Root `depth >= 2` reuses the previous
 *      depth's exact ranked order (`K_ROOT = 12`, `MIN_ROOT_SONARS = 2`), while
 *      huge states (`> 1.5M`) cap rockets to `HUGE_FIRES = 8`.
 *
 * 3. CHOSEN-BRANCH TRANSPOSITION CACHE (`ttCache`)
 *    - LRU `LinkedHashMap` keyed by `(BeliefState, oppSonarAlive)` (`CacheKey`),
 *      capped by `MAX_CACHE_ENTRIES` (80,000), `MAX_CACHE_SINGLE_STATES`
 *      (80,000), and `MAX_CACHE_TOTAL_STATES` (4,000,000) to prevent OOM.
 *    - At the end of each turn, `retainChosenBranchCache()` evicts entries from
 *      unchosen root branches (tracking `firstRootBranch` and `lastRootBranch`
 *      so shared transpositions are kept), keeping only the chosen subtree warm.
 *
 * 4. DYNAMIC ITERATIVE DEEPENING & TIME MANAGEMENT
 *    - Turn-1 Opening Book: Immediately plays center sonar `D4` (`(3, 3)`) when
 *      `turnCount == 1` and `states > 1.5M` (whether going first or second).
 *    - Scales max search depth dynamically by remaining states (`1` above 600k,
 *      `3` above 120k, `4` above 20k, `5` above 2k, `6` above 300, `8` <= 300)
 *      under a 3.5s safety budget (`TIME_BUDGET_NS`, < 5s hard limit).
 *
 * 5. TURNS-REMAINING EVALUATION FUNCTION
 *    - Leaf value estimates negative remaining turns:
 *      `-((11 - hits) + log2(nStates) / GAMMA) - (enemySonarAlive ? SONAR_COST : 0)`
 *      with `GAMMA = 3.6`, `SONAR_COST = 0.60`, and `-1.0` turn cost per ply.
 *    - Root `FIRE` actions add a small `HUNT_BONUS = 0.35 * sonarProb[r][c]`
 *      while the enemy sonar boat is alive (disabled once sunk).
 *
 * 6. STEP 2 DEFENSE: PLACEMENT & SILENT EVASION
 *    - Initial Placement (`placeBoats`): Samples 400 random placements, requires
 *      `mobility >= 5`, and scores against prior probabilities, a `+0.22` soft
 *      penalty in the D4 3x3 opening zone, `+0.15` per adjacent ship neighbor,
 *      `0.20 * maxSonarCells`, and `-0.02 * mobility`, picking from the best 10%.
 *    - Silent Evasion (`chooseSafestMove`): Predicts the opponent's view
 *      (`oppBelief.predict()` when `<= 300k` states), builds a softmax danger
 *      heatmap (`MOVE_BETA = 5.5`) with a `2.0x` protection weight on our sonar
 *      boat, and moves only if risk drops by at least `MOVE_MARGIN = 0.018`.
 * ============================================================================
 */
public final class AI {

    // Board geometry (7x7 grid, 4 boats totaling 4 + 3 + 2 + 2 = 11 squares)
    private static final int N = 7;
    private static final int NUM_BOATS = 4;
    private static final int BOAT_SQUARES = 11;

    // Time and memory limits
    private static final long TIME_BUDGET_NS = 3_500_000_000L; // 3.5s cap (project limit is 5s)
    private static final int MAX_CACHE_ENTRIES = 80_000;
    private static final double MAX_CACHE_SINGLE_STATES = 80_000.0;
    private static final double MAX_CACHE_TOTAL_STATES = 4_000_000.0;
    private static final int MAX_PLAYED_ENTRIES = 512;
    private static final double PREDICT_MAX_STATES = 300_000.0;

    // Search branching and pruning parameters
    private static final double HUGE_STATES = 1_500_000.0;
    private static final double DEEP_STATES = 600_000.0;
    private static final int HUGE_FIRES = 8;
    private static final int K_ROOT = 12;
    private static final int K_INNER = 4;
    private static final int MIN_ROOT_SONARS = 2;
    private static final int MIN_INNER_SONARS = 2;
    private static final double P_MIN = 0.005;
    private static final double PRUNE_PENALTY = 0.6;

    // Evaluation constants (negative turns remaining; won state = 0.0, so V_MAX = 0.0)
    private static final double GAMMA = 3.6;       // bits of uncertainty cleared per turn
    private static final double SONAR_COST = 0.60; // extra turn cost while opponent keeps sonar
    private static final double HUNT_BONUS = 0.35; // root bonus for targeting enemy sonar boat

    // Placement and defensive silent-move parameters
    private static final int PLACEMENT_SAMPLES = 400;
    private static final double MOVE_BETA = 5.5;
    private static final double SONAR_WEIGHT = 2.0;
    private static final double MOVE_MARGIN = 0.018;

    // Per-game state
    private int turnCount = 0;
    private int lastKnownSunkBoats = 0;
    private long searchDeadline = 0L;
    private List<Action> lastRootOrder = null;

    // Anti-loop memory: remembers attacks already tried from a given belief state
    private final Map<BeliefState, Set<String>> playedFromState =
        new LinkedHashMap<BeliefState, Set<String>>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<BeliefState, Set<String>> eldest) {
                return size() > MAX_PLAYED_ENTRIES;
            }
        };

    // Transposition cache keyed by (BeliefState, oppSonarAlive), bounded by entry count and total states
    private final Map<CacheKey, CacheEntry> ttCache = new LinkedHashMap<>(16384, 0.75f, true);
    private double totalCachedStates = 0.0;

    // =========================================================================
    // Public entry points: initial fleet placement & turn decision
    // =========================================================================

    /**
     * Samples candidate placements and picks randomly from the top 10% lowest-risk boards.
     * Favors mobile fleets that avoid high-probability squares, the D4 opening sonar zone,
     * touching ships, and dense 3x3 clusters.
     */
    public Placement placeBoats(Config cfg, Random rnd) {
        double[][] initProb = BeliefState.initial(cfg).getBoatProbabilities();
        List<Placement> pool = new ArrayList<>();
        List<Double> costs = new ArrayList<>();

        for (int attempt = 0; attempt < PLACEMENT_SAMPLES; attempt++) {
            Placement candidate = Placement.random(cfg, rnd);
            if (candidate.check(cfg) != null) continue;

            Board board = Board.fromPlacement(cfg, candidate);

            // Count how many legal 1-square moves the fleet has and reject cramped setups
            int mobility = 0;
            for (int i = 0; i < NUM_BOATS; i++) {
                if (board.canMove(i, 1)) mobility++;
                if (board.canMove(i, -1)) mobility++;
            }
            if (mobility < 5) continue;

            // Score placement risk: prior heatmap, D4 opening sonar zone, and adjacent ships
            double cost = 0.0;
            for (int i = 0; i < NUM_BOATS; i++) {
                Ship ship = board.boat(i);
                for (int k = 0; k < ship.length(); k++) {
                    int r = ship.cellRow(k);
                    int c = ship.cellCol(k);
                    cost += initProb[r][c];

                    // Soft penalty on the 3x3 D4 center so the opponent's turn-1 sonar misses more often
                    if (r >= 2 && r <= 4 && c >= 2 && c <= 4) {
                        cost += 0.22;
                    }

                    // Penalize ships touching each other so a single hit/sonar reveals less
                    for (int dr = -1; dr <= 1; dr++) {
                        for (int dc = -1; dc <= 1; dc++) {
                            if ((dr == 0 && dc == 0) || !board.inside(r + dr, c + dc)) continue;
                            Ship neighbor = board.shipAt(r + dr, c + dc);
                            if (neighbor != null && neighbor != ship) {
                                cost += 0.15;
                            }
                        }
                    }
                }
            }

            // Penalize the densest 3x3 sonar window on our board and reward extra mobility
            int maxSonarCells = 0;
            for (int r = 1; r < N - 1; r++) {
                for (int c = 1; c < N - 1; c++) {
                    int count = 0;
                    for (int dr = -1; dr <= 1; dr++) {
                        for (int dc = -1; dc <= 1; dc++) {
                            if (board.shipAt(r + dr, c + dc) != null) count++;
                        }
                    }
                    if (count > maxSonarCells) maxSonarCells = count;
                }
            }
            cost += 0.20 * maxSonarCells - 0.02 * mobility;

            pool.add(candidate);
            costs.add(cost);
        }

        if (pool.isEmpty()) {
            return Placement.random(cfg, rnd);
        }

        // Sort placements from lowest cost to highest and sample randomly from the best 10%
        Integer[] order = new Integer[pool.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Double.compare(costs.get(a), costs.get(b)));

        int topCount = Math.max(1, order.length / 10);
        return pool.get(order[rnd.nextInt(topCount)]);
    }

    /**
     * Chooses the best attack via iterative-deepening Expectimax under the time budget,
     * then pairs it with the safest silent boat move.
     */
    public Action findNextMove(GameView view, BeliefState myBelief, BeliefState oppBelief) {
        turnCount++;
        lastRootOrder = null;
        boolean oppHasSonar = oppBelief.isSonarAvailable();

        // Reset anti-loop memory whenever we sink a new enemy boat
        int sunkNow = myBelief.getNbrOfSunkBoats();
        if (sunkNow > lastKnownSunkBoats) {
            lastKnownSunkBoats = sunkNow;
            playedFromState.clear();
        }

        if (myBelief.isWon() || myBelief.getNbrOfStates() <= 0) {
            return myBelief.getAttacks().get(0);
        }

        // Opening book: on turn 1 (going 1st or 2nd), scan center D4 immediately
        if (turnCount == 1 && myBelief.getNbrOfStates() > HUGE_STATES && myBelief.isSonarAvailable()) {
            return chooseSafestMove(view, oppBelief, Action.sonar(3, 3));
        }

        searchDeadline = System.nanoTime() + TIME_BUDGET_NS;
        Action bestAttack = myBelief.getAttacks().get(0);

        // Seed fallback with whatever the cache already knows from the previous turn's branch
        CacheEntry initialHit = cacheGet(myBelief, oppHasSonar, null);
        if (initialHit != null && initialHit.bestAction != null) {
            bestAttack = initialHit.bestAction;
        }

        // Iterative deepening: keep going deeper until we hit max depth or run out of time
        int maxDepth = getMaxAllowedDepth(myBelief);
        for (int depth = 1; depth <= maxDepth; depth++) {
            Action candidate = runExpectimax(myBelief, oppHasSonar, depth);
            if (candidate != null) {
                bestAttack = candidate;
            } else {
                break; // time budget expired mid-depth; keep the completed previous depth's choice
            }
        }

        // Keep only the chosen root branch warm in cache so next turn starts deeper and cleaner
        retainChosenBranchCache(bestAttack);

        // Record this attack to prevent repeating fruitless moves from identical belief states
        if (myBelief.getNbrOfStates() <= 200_000) {
            playedFromState.computeIfAbsent(myBelief, k -> new HashSet<>()).add(actionKey(bestAttack));
        }

        return chooseSafestMove(view, oppBelief, bestAttack);
    }

    // =========================================================================
    // Iterative stack-based Expectimax search (OR = our attack, CHANCE = percept)
    // =========================================================================

    private Action runExpectimax(BeliefState rootState, boolean rootSonarAlive, int maxDepth) {
        Deque<SearchNode> stack = new ArrayDeque<>();
        OrNode root = new OrNode(null, maxDepth, null, rootState, rootSonarAlive, 1.0);
        stack.push(root);

        // Explicit DFS loop using a stack (no recursion)
        while (!stack.isEmpty()) {
            if (System.nanoTime() > searchDeadline) {
                return null;
            }

            SearchNode current = stack.peek();
            SearchNode child = current.nextChild();

            if (child != null) {
                stack.push(child);
            } else {
                stack.pop();

                // When an OR node finishes all its children, save root ordering and cache its result
                if (current instanceof OrNode) {
                    OrNode or = (OrNode) current;
                    if (or.parent == null) {
                        lastRootOrder = or.rankedActions();
                    }
                    if (or.bestAction != null && System.nanoTime() <= searchDeadline) {
                        Action branch = (or.parent == null) ? or.bestAction : or.rootBranch;
                        cachePut(or.state, or.sonarAlive, or.value, or.bestAction, or.depth, branch);
                    }
                }

                // Propagate finished child's value up to its parent
                if (current.parent != null) {
                    current.parent.onChildFinished(current);
                }
            }
        }

        return root.bestAction;
    }

    private abstract class SearchNode {
        final SearchNode parent;
        final int depth;
        final Action rootBranch;
        double value;

        SearchNode(SearchNode parent, int depth, Action rootBranch, double initialValue) {
            this.parent = parent;
            this.depth = depth;
            this.rootBranch = rootBranch;
            this.value = initialValue;
        }

        abstract SearchNode nextChild();
        abstract void onChildFinished(SearchNode child);
    }

    /**
     * OR node: picks the attack with maximum expected value.
     * At internal nodes, ranks candidates with fast 1-ply lookahead first (short-circuiting at depth 1).
     */
    private final class OrNode extends SearchNode {
        final BeliefState state;
        final boolean sonarAlive;
        final int parentScore;
        final int parentHits;
        final double probFromParent;
        final double[][] sonarProb;
        final List<Action> actions;
        final double[] childValues;

        int nextIdx = 0;
        Action bestAction = null;

        OrNode(SearchNode parent, int depth, Action rootBranch, BeliefState state,
               boolean sonarAlive, double probFromParent) {
            super(parent, depth, rootBranch, Double.NEGATIVE_INFINITY);
            this.state = state;
            this.sonarAlive = sonarAlive;
            this.parentScore = state.getScore();
            this.parentHits = countHits(state);
            this.probFromParent = probFromParent;

            // Only compute enemy sonar heatmap at the root when the belief state is manageable
            this.sonarProb = (parent == null && sonarAlive && state.getNbrOfStates() <= DEEP_STATES)
                ? state.getSonarBoatProbabilities()
                : null;

            // Terminal shortcuts: already won or empty belief state
            if (state.isWon()) {
                this.value = 0.0;
                this.actions = Collections.emptyList();
                this.childValues = null;
                return;
            }
            if (state.getNbrOfStates() <= 0) {
                this.value = evalLeaf(false, parentHits, 1.0, sonarAlive);
                this.actions = Collections.emptyList();
                this.childValues = null;
                return;
            }

            if (parent == null) {
                // Root node: use previous depth's order (if depth >= 2) or filtered attacks
                this.actions = selectRootActions(state, sonarAlive, depth);
                this.childValues = new double[this.actions.size()];
                Arrays.fill(this.childValues, Double.NEGATIVE_INFINITY);
            } else {
                // Internal node: score every usable attack in 1 ply to pick or shortlist the best ones
                this.childValues = null;
                this.actions = prepareInternalActions();
            }
        }

        /** Runs 1-ply fast lookahead on all usable attacks; returns empty list if depth == 1 or timed out. */
        private List<Action> prepareInternalActions() {
            List<Action> usable = filterUsableActions(state, false);
            double[] fastVals = new double[usable.size()];
            int bestIdx = -1;

            // Evaluate every candidate with fast RESULT and track the best 1-ply move
            for (int i = 0; i < usable.size(); i++) {
                if (System.nanoTime() > searchDeadline) {
                    return Collections.emptyList();
                }
                fastVals[i] = attackValueFast(state, usable.get(i), parentScore, parentHits, sonarAlive);
                if (bestIdx < 0 || fastVals[i] > fastVals[bestIdx]) {
                    bestIdx = i;
                }
            }

            if (bestIdx < 0) {
                this.value = evalLeaf(false, parentHits, state.getNbrOfStates(), sonarAlive);
                return Collections.emptyList();
            }

            // At depth 1, the fast 1-ply max is already our exact leaf value
            if (depth <= 1) {
                this.value = fastVals[bestIdx];
                this.bestAction = usable.get(bestIdx);
                return Collections.emptyList();
            }

            // Sort candidates best-first, promote cached best move, and keep top K_INNER with sonar quota
            Integer[] order = sortIndicesDesc(fastVals);
            List<Action> ranked = new ArrayList<>(usable.size());
            for (int idx : order) ranked.add(usable.get(idx));

            CacheEntry cached = cacheGet(state, sonarAlive, rootBranch);
            if (cached != null && cached.bestAction != null && ranked.remove(cached.bestAction)) {
                ranked.add(0, cached.bestAction);
            }

            double nStates = state.getNbrOfStates();
            int minSonars = (nStates > 200) ? MIN_INNER_SONARS : (nStates > 30 ? 1 : 0);
            return shortlistWithSonarQuota(ranked, K_INNER, minSonars);
        }

        @Override
        SearchNode nextChild() {
            if (nextIdx >= actions.size()) {
                return null;
            }
            int idx = nextIdx++;
            Action attack = actions.get(idx);
            Action branch = (parent == null) ? attack : rootBranch;

            // Add small root-only bonus for firing on squares likely to hold the enemy sonar boat
            double huntBonus = 0.0;
            if (parent == null && sonarProb != null && attack.type == Action.Type.FIRE) {
                huntBonus = HUNT_BONUS * sonarProb[attack.row][attack.col];
            }

            return new ChanceNode(this, depth, branch, state, parentScore, parentHits, sonarAlive, attack, huntBonus, idx);
        }

        @Override
        void onChildFinished(SearchNode child) {
            ChanceNode chance = (ChanceNode) child;
            double val = chance.value;

            if (childValues != null) {
                childValues[chance.actionIndex] = val;
            }
            if (val > this.value) {
                this.value = val;
                this.bestAction = chance.action;
            }
        }

        /** Returns root actions ordered by the scores observed in this iteration. */
        List<Action> rankedActions() {
            Integer[] order = sortIndicesDesc(childValues);
            List<Action> ranked = new ArrayList<>(actions.size());
            for (int i : order) ranked.add(actions.get(i));
            return ranked;
        }
    }

    /**
     * CHANCE node: computes the expected value of one attack across all possible percepts,
     * using Star-1 pruning (since every term is <= 0.0, running sum only decreases).
     */
    private final class ChanceNode extends SearchNode {
        final BeliefState parentState;
        final int parentScore;
        final int parentHits;
        final boolean parentSonarAlive;
        final Action action;
        final int actionIndex;

        Result result = null;
        Integer[] perceptOrder = null;
        int nextPercept = 0;

        ChanceNode(SearchNode parent, int depth, Action rootBranch, BeliefState parentState,
                   int parentScore, int parentHits, boolean parentSonarAlive,
                   Action action, double rootHuntBonus, int actionIndex) {
            // Spending a turn costs -1.0; root fire actions may include a sonar-hunt bonus
            super(parent, depth, rootBranch, -1.0 + rootHuntBonus);
            this.parentState = parentState;
            this.parentScore = parentScore;
            this.parentHits = parentHits;
            this.parentSonarAlive = parentSonarAlive;
            this.action = action;
            this.actionIndex = actionIndex;
        }

        @Override
        SearchNode nextChild() {
            // Depth 1 (root leaf): compute exact expected leaf value without early cutoff so root ranking stays exact
            if (depth == 1) {
                Result fastRes = parentState.extendsBeliefStateFast(action);
                for (int i = 0; i < fastRes.size(); i++) {
                    double p = fastRes.getProbability(i);
                    if (p <= 0.0 || fastRes.isWon(i)) continue;
                    boolean aliveAfter = isEnemySonarAliveAfter(fastRes, i, parentState, parentSonarAlive);
                    this.value += p * evalResultPercept(fastRes, i, parentScore, parentHits, aliveAfter);
                }
                return null;
            }

            // First visit at depth > 1: expand full percepts and sort them from most likely to least likely
            if (result == null) {
                result = parentState.extendsBeliefState(action);
                double[] probs = new double[result.size()];
                for (int i = 0; i < probs.length; i++) probs[i] = result.getProbability(i);
                perceptOrder = sortIndicesDesc(probs);
            }

            // Walk through percepts, pruning as soon as our running value drops to or below best sibling (alpha)
            double alpha = (parent != null) ? parent.value : Double.NEGATIVE_INFINITY;
            while (nextPercept < result.size()) {
                if (this.value <= alpha) {
                    return null; // Star-1 cutoff: all remaining percept values are <= 0.0
                }

                int i = perceptOrder[nextPercept++];
                double p = result.getProbability(i);
                if (p <= 0.0 || result.isWon(i)) {
                    continue; // winning adds p * 0.0
                }

                boolean aliveAfter = isEnemySonarAliveAfter(result, i, parentState, parentSonarAlive);

                // Skip full expansion for very unlikely percepts; approximate with leaf + remaining-ply penalty
                if (p < P_MIN) {
                    double leafVal = evalResultPercept(result, i, parentScore, parentHits, aliveAfter)
                        - PRUNE_PENALTY * (depth - 1);
                    this.value += p * leafVal;
                    continue;
                }

                BeliefState afterAttack = result.getBeliefState(i);
                if (afterAttack == null || afterAttack.isWon()) {
                    continue;
                }

                // Account for the opponent's possible silent move before our next turn
                BeliefState nextState = afterAttack.predict();
                if (nextState.isWon()) {
                    continue;
                }

                // Reuse cached value if this state was already searched at least as deep
                CacheEntry cached = cacheGet(nextState, aliveAfter, rootBranch);
                if (cached != null && cached.depth >= depth - 1) {
                    this.value += p * cached.value;
                    continue;
                }

                return new OrNode(this, depth - 1, rootBranch, nextState, aliveAfter, p);
            }

            return null;
        }

        @Override
        void onChildFinished(SearchNode child) {
            OrNode orChild = (OrNode) child;
            this.value += orChild.probFromParent * orChild.value;
        }
    }

    // =========================================================================
    // Action filtering, candidate shortlisting, and depth limits
    // =========================================================================

    private int getMaxAllowedDepth(BeliefState bs) {
        double states = bs.getNbrOfStates();
        if (states > DEEP_STATES) return 1;
        if (states > 120_000)     return 3;
        if (states > 20_000)      return 4;
        if (states > 2_000)       return 5;
        if (states > 300)         return 6;
        return 8;
    }

    private List<Action> selectRootActions(BeliefState bs, boolean sonarAlive, int depth) {
        // For depth >= 2, reuse the previous depth's ranked order, put cached best first, and keep top K_ROOT
        if (depth >= 2 && lastRootOrder != null && !lastRootOrder.isEmpty()) {
            List<Action> ordered = new ArrayList<>(lastRootOrder);
            CacheEntry cached = cacheGet(bs, sonarAlive, null);
            if (cached != null && cached.bestAction != null && ordered.remove(cached.bestAction)) {
                ordered.add(0, cached.bestAction);
            }
            int minSonars = (bs.getNbrOfStates() > 30) ? MIN_ROOT_SONARS : 1;
            return shortlistWithSonarQuota(ordered, K_ROOT, minSonars);
        }

        List<Action> usable = filterUsableActions(bs, true);
        if (bs.getNbrOfStates() <= HUGE_STATES) {
            return usable;
        }

        // On huge belief states, keep all interior sonars plus only the most promising rockets
        double[][] intactProb = bs.getIntactBoatProbabilities();
        List<Action> fires = new ArrayList<>();
        List<Action> selected = new ArrayList<>();
        for (Action a : usable) {
            if (a.type == Action.Type.SONAR) selected.add(a);
            else fires.add(a);
        }
        fires.sort((a, b) -> Double.compare(intactProb[b.row][b.col], intactProb[a.row][a.col]));
        selected.addAll(fires.subList(0, Math.min(HUGE_FIRES, fires.size())));
        return selected;
    }

    /**
     * Filters out useless attacks: already-hit squares, guaranteed-miss squares (when states <= 5000),
     * border/corner sonars (always dominated by interior 3x3 scans), and root anti-loop repeats.
     */
    private List<Action> filterUsableActions(BeliefState bs, boolean isRoot) {
        double[][] intactProb = (bs.getNbrOfStates() <= 5_000) ? bs.getIntactBoatProbabilities() : null;
        Set<String> alreadyPlayed = (isRoot && bs.getNbrOfStates() <= 200_000)
            ? playedFromState.get(bs)
            : null;

        List<Action> res = new ArrayList<>();
        for (Action a : bs.getAttacks()) {
            if (alreadyPlayed != null && alreadyPlayed.contains(actionKey(a))) continue;

            if (a.type == Action.Type.FIRE) {
                if (bs.isHit(a.row, a.col)) continue;
                if (intactProb != null && intactProb[a.row][a.col] <= 0.0) continue;
                res.add(a);
            } else {
                // Hard stop on edge sonars: shifting 1 square inward strictly covers more squares
                if (a.row > 0 && a.row < N - 1 && a.col > 0 && a.col < N - 1) {
                    res.add(a);
                }
            }
        }

        // Safety fallback if anti-loop filtering removed every legal attack
        if (res.isEmpty()) {
            if (alreadyPlayed != null) playedFromState.remove(bs);
            return new ArrayList<>(bs.getAttacks());
        }
        return res;
    }

    /**
     * Keeps the top `limit` actions from `ordered`, swapping out the lowest-ranked rockets
     * if needed so at least `minSonars` sonar scans remain in the shortlist.
     */
    private static List<Action> shortlistWithSonarQuota(List<Action> ordered, int limit, int minSonars) {
        if (ordered.size() <= limit) return ordered;

        List<Action> selected = new ArrayList<>(ordered.subList(0, limit));
        int sonars = 0;
        for (Action a : selected) {
            if (a.type == Action.Type.SONAR) sonars++;
        }

        // Replace worst rockets from the back of the shortlist with the highest-ranked missing sonars
        int replaceSlot = limit - 1;
        for (int i = limit; i < ordered.size() && sonars < minSonars; i++) {
            Action cand = ordered.get(i);
            if (cand.type != Action.Type.SONAR) continue;
            while (replaceSlot >= 0 && selected.get(replaceSlot).type == Action.Type.SONAR) {
                replaceSlot--;
            }
            if (replaceSlot < 0) break;
            selected.set(replaceSlot--, cand);
            sonars++;
        }
        return selected;
    }

    // =========================================================================
    // Leaf evaluation (negative estimated turns remaining)
    // =========================================================================

    private static int countHits(BeliefState bs) {
        int hits = 0;
        for (int r = 0; r < N; r++) {
            for (int c = 0; c < N; c++) {
                if (bs.isHit(r, c)) hits++;
            }
        }
        return hits;
    }

    private static double evalLeaf(boolean isWon, int hits, double nbrOfStates, boolean enemySonarAlive) {
        if (isWon) return 0.0;
        double bits = Math.log(Math.max(nbrOfStates, 1.0)) / Math.log(2.0);
        return -((BOAT_SQUARES - hits) + (bits / GAMMA)) - (enemySonarAlive ? SONAR_COST : 0.0);
    }

    private static double evalResultPercept(Result res, int idx, int parentScore, int parentHits, boolean enemySonarAlive) {
        if (res.isWon(idx)) return 0.0;
        int hits = parentHits + (res.getScore(idx) > parentScore ? 1 : 0);
        return evalLeaf(false, hits, res.getNbrOfStates(idx), enemySonarAlive);
    }

    private double attackValueFast(BeliefState bs, Action a, int parentScore, int parentHits, boolean sonarAlive) {
        Result res = bs.extendsBeliefStateFast(a);
        double val = -1.0;
        for (int i = 0; i < res.size(); i++) {
            double p = res.getProbability(i);
            if (p <= 0.0 || res.isWon(i)) continue;
            boolean aliveAfter = isEnemySonarAliveAfter(res, i, bs, sonarAlive);
            val += p * evalResultPercept(res, i, parentScore, parentHits, aliveAfter);
        }
        return val;
    }

    private static boolean isEnemySonarAliveAfter(Result res, int idx, BeliefState parent, boolean wasAlive) {
        if (!wasAlive) return false;
        if (res.getNbrOfSunkBoats(idx) > parent.getNbrOfSunkBoats()) {
            String percept = res.getPercept(idx);
            if (percept != null && percept.toUpperCase().contains("SONAR")) {
                return false;
            }
        }
        return true;
    }

    // =========================================================================
    // Defense: choosing the safest silent move
    // =========================================================================

    /**
     * Evaluates every legal silent move (including staying put) against the opponent's
     * predicted heatmap of our intact boat squares, moving only if risk drops by MOVE_MARGIN.
     */
    private Action chooseSafestMove(GameView view, BeliefState oppBelief, Action bestAttack) {
        if (view == null || view.myBoard == null) return bestAttack;
        List<Action> moves = view.myBoard.getMoves(bestAttack);
        if (moves.size() <= 1) return bestAttack;

        // Predict opponent's view of our grid (skip predict if their belief state is huge)
        BeliefState oppFuture = (oppBelief.getNbrOfStates() <= PREDICT_MAX_STATES)
            ? oppBelief.predict()
            : oppBelief;
        double[][] danger = oppFuture.getIntactBoatProbabilities();

        // Build softmax danger heatmap over the 7x7 grid
        double[][] heat = new double[N][N];
        double normZ = 0.0;
        for (int r = 0; r < N; r++) {
            for (int c = 0; c < N; c++) {
                heat[r][c] = Math.exp(MOVE_BETA * danger[r][c]);
                normZ += heat[r][c];
            }
        }

        // Only move if a candidate strictly beats staying put by at least MOVE_MARGIN
        double stayRisk = computeBoardRisk(view.myBoard, heat, normZ);
        double bestRisk = stayRisk - MOVE_MARGIN;
        Action bestFullAction = bestAttack;

        for (int i = 1; i < moves.size(); i++) {
            Action candidate = moves.get(i);
            double risk = computeBoardRisk(view.myBoard.afterMove(candidate), heat, normZ);
            if (risk < bestRisk) {
                bestRisk = risk;
                bestFullAction = candidate;
            }
        }
        return bestFullAction;
    }

    private double computeBoardRisk(Board board, double[][] heat, double normZ) {
        double risk = 0.0;
        for (int i = 0; i < NUM_BOATS; i++) {
            Ship ship = board.boat(i);
            if (ship.isSunk()) continue;

            double weight = ship.isSonarBoat() ? SONAR_WEIGHT : 1.0;
            for (int k = 0; k < ship.length(); k++) {
                if (ship.isDamaged(k)) continue;
                risk += weight * (heat[ship.cellRow(k)][ship.cellCol(k)] / normZ);
            }
        }
        return risk;
    }

    // =========================================================================
    // Transposition cache & small helpers
    // =========================================================================

    private CacheEntry cacheGet(BeliefState state, boolean sonarAlive, Action activeBranch) {
        if (state.getNbrOfStates() > MAX_CACHE_SINGLE_STATES) return null;
        CacheEntry entry = ttCache.get(new CacheKey(state, sonarAlive));
        if (entry != null && activeBranch != null) {
            entry.touch(turnCount, activeBranch);
        }
        return entry;
    }

    private void cachePut(BeliefState state, boolean sonarAlive, double value, Action bestAction, int depth, Action rootBranch) {
        double nStates = state.getNbrOfStates();
        if (nStates <= 0.0 || nStates > MAX_CACHE_SINGLE_STATES) return;

        CacheKey key = new CacheKey(state, sonarAlive);
        CacheEntry prev = ttCache.get(key);
        if (prev != null && prev.depth > depth) {
            prev.touch(turnCount, rootBranch);
            return;
        }
        if (prev == null) {
            totalCachedStates += nStates;
        }

        // Preserve firstRootBranch from this turn so shared transpositions stay linked to the chosen branch
        CacheEntry fresh = new CacheEntry(value, bestAction, depth, turnCount, rootBranch);
        if (prev != null && prev.lastTurn == turnCount && prev.firstRootBranch != null) {
            fresh.firstRootBranch = prev.firstRootBranch;
        }
        ttCache.put(key, fresh);

        // Evict least-recently-used entries if total cached states or entry count exceeds our cap
        if (totalCachedStates > MAX_CACHE_TOTAL_STATES || ttCache.size() > MAX_CACHE_ENTRIES) {
            Iterator<Map.Entry<CacheKey, CacheEntry>> it = ttCache.entrySet().iterator();
            while ((totalCachedStates > MAX_CACHE_TOTAL_STATES || ttCache.size() > MAX_CACHE_ENTRIES) && it.hasNext()) {
                Map.Entry<CacheKey, CacheEntry> eldest = it.next();
                if (eldest.getValue() == fresh) continue;
                totalCachedStates -= eldest.getKey().state.getNbrOfStates();
                it.remove();
            }
            if (totalCachedStates < 0.0) totalCachedStates = 0.0;
        }
    }

    /** Evicts every cache entry that was not touched inside the root branch we actually chose. */
    private void retainChosenBranchCache(Action chosenAttack) {
        if (chosenAttack == null || ttCache.isEmpty()) return;
        Action baseChosen = chosenAttack.withoutMove();

        Iterator<Map.Entry<CacheKey, CacheEntry>> it = ttCache.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<CacheKey, CacheEntry> e = it.next();
            if (!e.getValue().matchesBranch(turnCount, baseChosen)) {
                totalCachedStates -= e.getKey().state.getNbrOfStates();
                it.remove();
            }
        }
        if (totalCachedStates < 0.0) totalCachedStates = 0.0;
    }

    private static Integer[] sortIndicesDesc(double[] values) {
        Integer[] idx = new Integer[values.length];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> Double.compare(values[b], values[a]));
        return idx;
    }

    private static String actionKey(Action a) {
        return (a.type == Action.Type.FIRE ? "F:" : "S:") + a.row + "," + a.col;
    }

    private static boolean sameAttack(Action a, Action b) {
        return a.type == b.type && a.row == b.row && a.col == b.col;
    }

    private static final class CacheKey {
        final BeliefState state;
        final boolean sonarAlive;
        final int hash;

        CacheKey(BeliefState state, boolean sonarAlive) {
            this.state = state;
            this.sonarAlive = sonarAlive;
            this.hash = 31 * state.hashCode() + (sonarAlive ? 1231 : 1237);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof CacheKey)) return false;
            CacheKey other = (CacheKey) o;
            return sonarAlive == other.sonarAlive && state.equals(other.state);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    private static final class CacheEntry {
        final double value;
        final Action bestAction;
        final int depth;
        int lastTurn;
        Action firstRootBranch;
        Action lastRootBranch;

        CacheEntry(double value, Action bestAction, int depth, int lastTurn, Action rootBranch) {
            this.value = value;
            this.bestAction = bestAction;
            this.depth = depth;
            this.lastTurn = lastTurn;
            this.firstRootBranch = rootBranch;
            this.lastRootBranch = rootBranch;
        }

        void touch(int turn, Action branch) {
            if (branch == null) return;
            if (this.lastTurn != turn) {
                this.lastTurn = turn;
                this.firstRootBranch = branch;
                this.lastRootBranch = branch;
            } else {
                this.lastRootBranch = branch;
            }
        }

        boolean matchesBranch(int turn, Action chosen) {
            if (this.lastTurn != turn) return false;
            return (firstRootBranch != null && sameAttack(firstRootBranch, chosen))
                || (lastRootBranch != null && sameAttack(lastRootBranch, chosen));
        }
    }
}
