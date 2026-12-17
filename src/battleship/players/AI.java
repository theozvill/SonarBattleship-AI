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
import battleship.engine.Event;
import battleship.engine.FireResult;
import battleship.engine.GameView;
import battleship.engine.Placement;
import battleship.engine.Ship;

/**
 * Sonar Battleship AI - Strategy & Architecture Overview
 *
 * 1. Iterative Stack-Based Expectimax
 *    - Models the game as an AND-OR tree: OR nodes pick the attack (FIRE/SONAR)
 *      with maximum expected value, while CHANCE nodes average over all possible
 *      percepts weighted by their exact belief-state probability.
 *    - Uses an explicit stack (no recursion) with bottom-up propagation so we can
 *      stop cleanly as soon as the turn deadline expires.
 *    - Accounts for silent opponent movement between turns via BeliefState.predict(),
 *      and uses extendsBeliefStateFast() at leaves and for internal move ordering.
 *
 * 2. Pruning, Filtering & Move Ordering
 *    - Star-1 Pruning: every non-win value is <= 0.0 (win = 0.0), so a CHANCE node
 *      stops once its running sum drops to or below the parent's best sibling (alpha).
 *    - Percepts at depth > 1 are sorted most-likely first to trigger cutoffs early.
 *    - Rare percepts (< 0.005) are approximated directly as leaves with a depth penalty.
 *    - Action filtering drops already-hit cells, zero-prob shots (<= 5k states), edge
 *      sonars, and repeated attacks from identical states; recent misses get a penalty.
 *    - Internal OR nodes shortlist the top 4 actions (keeping up to 2 sonars); root
 *      depth >= 2 reuses the previous depth's ordering (top 12, at least 2 sonars).
 *
 * 3. Chosen-Branch Transposition Cache
 *    - LRU cache keyed by (BeliefState, oppSonarAlive), bounded by entry count and
 *      total cached states to avoid memory issues.
 *    - After each turn, only entries touched under the chosen root branch are kept.
 *
 * 4. Iterative Deepening & Evaluation
 *    - Turn-1 opening: immediately plays center sonar D4 when states > 1.5M.
 *    - Max depth scales from 1 (> 600k states) up to 8 (<= 300 states) within a 3.5s
 *      time budget.
 *    - Leaf heuristic estimates negative remaining turns:
 *      -((11 - hits) + log2(nStates) / 4.2) - (enemySonarAlive ? 0.60 : 0),
 *      plus a small root bonus for firing on likely enemy sonar squares.
 *
 * 5. Placement & Silent Evasion
 *    - Samples 400 random placements with mobility >= 5, penalizes high-prior cells,
 *      the D4 3x3 center, touching ships, and dense 3x3 clusters, then picks from top 10%.
 *    - Picks a silent boat move using a softmax danger map of the opponent's predicted
 *      belief (2x weight on our sonar boat), moving only if risk drops by >= 0.018.
 * 
 * 
 * ========================BONUS==========================
 * 6. Bonus : Greedy Version (AI.GreedyAI)
 *    - Purely algorithmic greedy solver included at the bottom of this file as a bonus.
 *    - Uses BeliefState cell probability percentages directly (no tree search or Expectimax)
 *      with hit follow-up, confidence-threshold firing, entropy sonar, and danger-based moves.
 *    - Not active by default; AI itself runs the Expectimax engine above.
 */
public final class AI {

    // Board size and fleet info
    private static final int GRID_SIZE = 7;
    private static final int BOAT_COUNT = 4;
    private static final int TOTAL_SHIP_CELLS = 11;

    // Time and cache limits
    private static final long TIME_BUDGET_NS = 3_500_000_000L; // 3.5s limit
    private static final int MAX_CACHE_ENTRIES = 80_000;
    private static final double MAX_CACHE_SINGLE_STATES = 80_000.0;
    private static final double MAX_CACHE_TOTAL_STATES = 4_000_000.0;
    private static final int MAX_HISTORY_ENTRIES = 512;
    private static final double PREDICT_STATE_LIMIT = 300_000.0;

    // Search and pruning settings
    private static final double HUGE_STATE_THRESHOLD = 1_500_000.0;
    private static final double DEEP_STATE_THRESHOLD = 600_000.0;
    private static final int HUGE_STATE_FIRES = 8;
    private static final int ROOT_BRANCH_LIMIT = 12;
    private static final int INNER_BRANCH_LIMIT = 4;
    private static final int MIN_ROOT_SONARS = 2;
    private static final int MIN_INNER_SONARS = 2;
    private static final double RARE_PERCEPT_PROB = 0.005;
    private static final double PRUNE_PENALTY = 0.6;

    // Leaf evaluation weights (negative turns left, 0 = win)
    private static final double INFO_GAIN_RATE = 4.2;
    private static final double SONAR_PENALTY = 0.60;
    private static final double SONAR_HUNT_BONUS = 0.35;

    // Placement and move defense settings
    private static final int PLACEMENT_SAMPLES = 400;
    private static final double HEATMAP_BETA = 5.5;
    private static final double SONAR_PROTECTION = 2.0;
    private static final double MIN_RISK_DROP = 0.018;

    // Game state
    private GameView latestView = null;
    private int turnNumber = 0;
    private int prevSunkCount = 0;
    private long deadlineNs = 0L;
    private List<Action> prevRootOrder = null;

    // Remember tried attacks per state to avoid loops
    private final Map<BeliefState, Set<String>> triedAttacks =
        new LinkedHashMap<BeliefState, Set<String>>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<BeliefState, Set<String>> eldest) {
                return size() > MAX_HISTORY_ENTRIES;
            }
        };

    // Transposition cache
    private final Map<CacheKey, CacheEntry> cache = new LinkedHashMap<>(16384, 0.75f, true);
    private double cachedStateSum = 0.0;

    // Placement and turn decision

    // Sample random placements and pick from the safest 10%
    public Placement placeBoats(Config cfg, Random rnd) {
        double[][] priorProb = BeliefState.initial(cfg).getBoatProbabilities();
        List<Placement> candidates = new ArrayList<>();
        List<Double> scores = new ArrayList<>();

        // Sample random valid layouts and score each one by exposure and mobility
        for (int s = 0; s < PLACEMENT_SAMPLES; s++) {
            Placement layout = Placement.random(cfg, rnd);
            if (layout.check(cfg) != null) continue;

            Board board = Board.fromPlacement(cfg, layout);

            // Count how many 1-step moves are available; discard cramped layouts
            int mobility = 0;
            for (int b = 0; b < BOAT_COUNT; b++) {
                if (board.canMove(b, 1)) mobility++;
                if (board.canMove(b, -1)) mobility++;
            }
            if (mobility < 5) continue;

            // Accumulate risk across all ship cells (prior heat, center D4 zone, touching ships)
            double riskScore = 0.0;
            for (int b = 0; b < BOAT_COUNT; b++) {
                Ship ship = board.boat(b);
                for (int k = 0; k < ship.length(); k++) {
                    int row = ship.cellRow(k);
                    int col = ship.cellCol(k);
                    riskScore += priorProb[row][col];

                    // Avoid crowding the 3x3 D4 center where opponents usually open with sonar
                    if (row >= 2 && row <= 4 && col >= 2 && col <= 4) {
                        riskScore += 0.22;
                    }

                    // Penalize adjacent ships so one hit or sonar reveals less information
                    for (int dr = -1; dr <= 1; dr++) {
                        for (int dc = -1; dc <= 1; dc++) {
                            if ((dr == 0 && dc == 0) || !board.inside(row + dr, col + dc)) continue;
                            Ship adjacent = board.shipAt(row + dr, col + dc);
                            if (adjacent != null && adjacent != ship) {
                                riskScore += 0.15;
                            }
                        }
                    }
                }
            }

            // Find the densest 3x3 window on the board to avoid clumping ships together
            int maxWindowCells = 0;
            for (int r = 1; r < GRID_SIZE - 1; r++) {
                for (int c = 1; c < GRID_SIZE - 1; c++) {
                    int cellsInWindow = 0;
                    for (int dr = -1; dr <= 1; dr++) {
                        for (int dc = -1; dc <= 1; dc++) {
                            if (board.shipAt(r + dr, c + dc) != null) cellsInWindow++;
                        }
                    }
                    if (cellsInWindow > maxWindowCells) maxWindowCells = cellsInWindow;
                }
            }
            riskScore += 0.20 * maxWindowCells - 0.02 * mobility;

            candidates.add(layout);
            scores.add(riskScore);
        }

        if (candidates.isEmpty()) {
            return Placement.random(cfg, rnd);
        }

        // Rank candidates from lowest risk to highest and pick randomly in the best 10%
        Integer[] indices = new Integer[candidates.size()];
        for (int i = 0; i < indices.length; i++) indices[i] = i;
        Arrays.sort(indices, (a, b) -> Double.compare(scores.get(a), scores.get(b)));

        int poolSize = Math.max(1, indices.length / 10);
        return candidates.get(indices[rnd.nextInt(poolSize)]);
    }

    // Pick best attack with iterative-deepening Expectimax, then attach safest silent move
    public Action findNextMove(GameView view, BeliefState myBelief, BeliefState oppBelief) {
        turnNumber++;
        latestView = view;
        prevRootOrder = null;
        boolean enemySonarAlive = oppBelief.isSonarAvailable();

        // Clear anti-loop memory whenever we sink another enemy ship
        int sunkNow = myBelief.getNbrOfSunkBoats();
        if (sunkNow > prevSunkCount) {
            prevSunkCount = sunkNow;
            triedAttacks.clear();
        }

        if (myBelief.isWon() || myBelief.getNbrOfStates() <= 0) {
            return myBelief.getAttacks().get(0);
        }

        // Turn-1 opening: scan the center D4 square right away
        if (turnNumber == 1 && myBelief.getNbrOfStates() > HUGE_STATE_THRESHOLD && myBelief.isSonarAvailable()) {
            return chooseSafestMove(view, oppBelief, Action.sonar(3, 3));
        }

        deadlineNs = System.nanoTime() + TIME_BUDGET_NS;
        Action bestAttack = myBelief.getAttacks().get(0);

        // If we already have a cached best move from last turn's branch, use it as our fallback
        CacheEntry cachedRoot = cacheGet(myBelief, enemySonarAlive, null);
        if (cachedRoot != null && cachedRoot.bestAction != null
                && getRepeatMissPenalty(view, myBelief, cachedRoot.bestAction) == 0.0) {
            bestAttack = cachedRoot.bestAction;
        }

        // Iterative deepening: deepen ply by ply until we hit the cap or run out of time
        int maxDepth = getMaxAllowedDepth(myBelief);
        for (int d = 1; d <= maxDepth; d++) {
            Action found = runExpectimax(myBelief, enemySonarAlive, d);
            if (found != null) {
                bestAttack = found;
            } else {
                // Deadline expired mid-iteration; keep the last completed depth's move
                break;
            }
        }

        // Prune cache to keep only the subtree under our chosen attack warm for next turn
        retainChosenBranchCache(bestAttack);

        // Save the chosen attack for this belief state so we don't repeat fruitless moves
        if (myBelief.getNbrOfStates() <= 200_000) {
            triedAttacks.computeIfAbsent(myBelief, k -> new HashSet<>()).add(actionKey(bestAttack));
        }

        return chooseSafestMove(view, oppBelief, bestAttack);
    }

    // Iterative stack-based Expectimax search

    private Action runExpectimax(BeliefState rootState, boolean rootSonarAlive, int maxDepth) {
        Deque<SearchNode> stack = new ArrayDeque<>();
        OrNode root = new OrNode(null, maxDepth, null, rootState, rootSonarAlive, 1.0);
        stack.push(root);

        // Explicit DFS loop over the search stack
        while (!stack.isEmpty()) {
            if (System.nanoTime() > deadlineNs) {
                return null;
            }

            SearchNode top = stack.peek();
            SearchNode next = top.nextChild();

            if (next != null) {
                // Descend into the next child node
                stack.push(next);
            } else {
                // All children finished: pop node and record OR node results
                stack.pop();

                if (top instanceof OrNode) {
                    OrNode orNode = (OrNode) top;
                    if (orNode.parent == null) {
                        prevRootOrder = orNode.rankedActions();
                    }
                    if (orNode.bestAction != null && System.nanoTime() <= deadlineNs) {
                        Action branch = (orNode.parent == null) ? orNode.bestAction : orNode.rootBranch;
                        cachePut(orNode.state, orNode.sonarAlive, orNode.value, orNode.bestAction, orNode.depth, branch);
                    }
                }

                // Pass this node's computed value back up to its parent
                if (top.parent != null) {
                    top.parent.onChildFinished(top);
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

    // OR node: picks the attack with max expected value
    private final class OrNode extends SearchNode {
        final BeliefState state;
        final boolean sonarAlive;
        final int parentScore;
        final int parentHits;
        final double probFromParent;
        final double[][] sonarHeatmap;
        final List<Action> actions;
        final double[] actionScores;

        int cursor = 0;
        Action bestAction = null;

        OrNode(SearchNode parent, int depth, Action rootBranch, BeliefState state,
               boolean sonarAlive, double probFromParent) {
            super(parent, depth, rootBranch, Double.NEGATIVE_INFINITY);
            this.state = state;
            this.sonarAlive = sonarAlive;
            this.parentScore = state.getScore();
            this.parentHits = countHits(state);
            this.probFromParent = probFromParent;

            // Compute enemy sonar probabilities only at the root when state count is reasonable
            this.sonarHeatmap = (parent == null && sonarAlive && state.getNbrOfStates() <= DEEP_STATE_THRESHOLD)
                ? state.getSonarBoatProbabilities()
                : null;

            // Check terminal states (already won or empty belief)
            if (state.isWon()) {
                this.value = 0.0;
                this.actions = Collections.emptyList();
                this.actionScores = null;
                return;
            }
            if (state.getNbrOfStates() <= 0) {
                this.value = evalLeaf(false, parentHits, 1.0, sonarAlive);
                this.actions = Collections.emptyList();
                this.actionScores = null;
                return;
            }

            if (parent == null) {
                // Root node: reuse previous depth's ordering or filter all usable attacks
                this.actions = selectRootActions(state, sonarAlive, depth);
                this.actionScores = new double[this.actions.size()];
                Arrays.fill(this.actionScores, Double.NEGATIVE_INFINITY);
            } else {
                // Internal node: run fast 1-ply scoring to either solve depth 1 or shortlist moves
                this.actionScores = null;
                this.actions = prepareInternalActions();
            }
        }

        // Fast 1-ply lookahead over usable attacks to solve depth 1 or build a shortlist
        private List<Action> prepareInternalActions() {
            List<Action> usable = filterUsableActions(state, false);
            double[] fastScores = new double[usable.size()];
            int bestIdx = -1;

            // Loop over all usable attacks and find the max 1-ply expected value
            for (int i = 0; i < usable.size(); i++) {
                if (System.nanoTime() > deadlineNs) {
                    return Collections.emptyList();
                }
                fastScores[i] = attackValueFast(state, usable.get(i), parentScore, parentHits, sonarAlive);
                if (bestIdx < 0 || fastScores[i] > fastScores[bestIdx]) {
                    bestIdx = i;
                }
            }

            if (bestIdx < 0) {
                this.value = evalLeaf(false, parentHits, state.getNbrOfStates(), sonarAlive);
                return Collections.emptyList();
            }

            // At depth 1 we already have the exact leaf maximum, no need to push children
            if (depth <= 1) {
                this.value = fastScores[bestIdx];
                this.bestAction = usable.get(bestIdx);
                return Collections.emptyList();
            }

            // Order attacks best-first, put any cached best move at index 0, and apply sonar quota
            Integer[] sortedIdx = sortIndicesDesc(fastScores);
            List<Action> ranked = new ArrayList<>(usable.size());
            for (int idx : sortedIdx) ranked.add(usable.get(idx));

            CacheEntry cached = cacheGet(state, sonarAlive, rootBranch);
            if (cached != null && cached.bestAction != null && ranked.remove(cached.bestAction)) {
                ranked.add(0, cached.bestAction);
            }

            double stateCount = state.getNbrOfStates();
            int minSonars = (stateCount > 200) ? MIN_INNER_SONARS : (stateCount > 30 ? 1 : 0);
            return shortlistWithSonarQuota(ranked, INNER_BRANCH_LIMIT, minSonars);
        }

        @Override
        SearchNode nextChild() {
            if (cursor >= actions.size()) {
                return null;
            }
            int idx = cursor++;
            Action attack = actions.get(idx);
            Action branch = (parent == null) ? attack : rootBranch;

            // Give root FIRE actions a small bonus when targeting likely enemy sonar cells
            double huntBonus = 0.0;
            if (parent == null && sonarHeatmap != null && attack.type == Action.Type.FIRE) {
                huntBonus = SONAR_HUNT_BONUS * sonarHeatmap[attack.row][attack.col];
            }

            return new ChanceNode(this, depth, branch, state, parentScore, parentHits, sonarAlive, attack, huntBonus, idx);
        }

        @Override
        void onChildFinished(SearchNode child) {
            ChanceNode chance = (ChanceNode) child;
            double score = chance.value;

            // Penalize root shots on squares we recently missed to avoid firing loops
            if (parent == null && score > Double.NEGATIVE_INFINITY) {
                score -= getRepeatMissPenalty(latestView, state, chance.action);
            }

            if (actionScores != null) {
                actionScores[chance.actionIndex] = score;
            }
            // Update max value and best attack seen so far
            if (score > this.value) {
                this.value = score;
                this.bestAction = chance.action;
            }
        }

        // Sort root actions by score from this iteration
        List<Action> rankedActions() {
            Integer[] sortedIdx = sortIndicesDesc(actionScores);
            List<Action> ranked = new ArrayList<>(actions.size());
            for (int i : sortedIdx) ranked.add(actions.get(i));
            return ranked;
        }
    }

    // CHANCE node: averages expected value over percepts with Star-1 pruning
    private final class ChanceNode extends SearchNode {
        final BeliefState parentState;
        final int parentScore;
        final int parentHits;
        final boolean parentSonarAlive;
        final Action action;
        final int actionIndex;

        Result percepts = null;
        Integer[] perceptOrder = null;
        int perceptIdx = 0;

        ChanceNode(SearchNode parent, int depth, Action rootBranch, BeliefState parentState,
                   int parentScore, int parentHits, boolean parentSonarAlive,
                   Action action, double rootHuntBonus, int actionIndex) {
            // Every turn costs -1.0; root fire actions may add a small sonar-hunt bonus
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
            // At depth 1 (root leaf), sum all fast percepts without pruning so root ranking is exact
            if (depth == 1) {
                Result fastRes = parentState.extendsBeliefStateFast(action);
                for (int i = 0; i < fastRes.size(); i++) {
                    double prob = fastRes.getProbability(i);
                    if (prob <= 0.0 || fastRes.isWon(i)) continue;
                    boolean aliveAfter = isEnemySonarAliveAfter(fastRes, i, parentState, parentSonarAlive);
                    this.value += prob * evalResultPercept(fastRes, i, parentScore, parentHits, aliveAfter);
                }
                return null;
            }

            // On first visit at depth > 1, expand belief percepts and sort them most-probable first
            if (percepts == null) {
                percepts = parentState.extendsBeliefState(action);
                double[] probs = new double[percepts.size()];
                for (int i = 0; i < probs.length; i++) probs[i] = percepts.getProbability(i);
                perceptOrder = sortIndicesDesc(probs);
            }

            // Look over belief percepts in descending probability order with Star-1 cutoff
            double alpha = (parent != null) ? parent.value : Double.NEGATIVE_INFINITY;
            while (perceptIdx < percepts.size()) {
                if (this.value <= alpha) {
                    // Remaining percept values are <= 0.0, so this branch can no longer beat alpha
                    return null;
                }

                int i = perceptOrder[perceptIdx++];
                double prob = percepts.getProbability(i);
                if (prob <= 0.0 || percepts.isWon(i)) {
                    continue; // winning state contributes prob * 0.0
                }

                boolean aliveAfter = isEnemySonarAliveAfter(percepts, i, parentState, parentSonarAlive);

                // Approximate very rare percepts directly as leaves instead of expanding them
                if (prob < RARE_PERCEPT_PROB) {
                    double leafScore = evalResultPercept(percepts, i, parentScore, parentHits, aliveAfter)
                        - PRUNE_PENALTY * (depth - 1);
                    this.value += prob * leafScore;
                    continue;
                }

                BeliefState afterAttack = percepts.getBeliefState(i);
                if (afterAttack == null || afterAttack.isWon()) {
                    continue;
                }

                // Predict opponent's possible silent boat movement before our next turn
                BeliefState nextBelief = afterAttack.predict();
                if (nextBelief.isWon()) {
                    continue;
                }

                // Check transposition cache before creating a new OR node
                CacheEntry cached = cacheGet(nextBelief, aliveAfter, rootBranch);
                if (cached != null && cached.depth >= depth - 1) {
                    this.value += prob * cached.value;
                    continue;
                }

                return new OrNode(this, depth - 1, rootBranch, nextBelief, aliveAfter, prob);
            }

            return null;
        }

        @Override
        void onChildFinished(SearchNode child) {
            OrNode orChild = (OrNode) child;
            this.value += orChild.probFromParent * orChild.value;
        }
    }

    // Action filtering, shortlisting, and depth limits

    // Penalize re-firing at squares that recently missed
    private static double getRepeatMissPenalty(GameView view, BeliefState bs, Action action) {
        if (view == null || view.history == null || action.type != Action.Type.FIRE) return 0.0;
        if (bs.getNbrOfStates() <= 10) return 0.0;

        double penalty = 0.0;
        int myTurns = 0;
        // Walk backward through recent game history to check our last 4 turns
        for (int i = view.history.size() - 1; i >= 0 && myTurns < 4; i--) {
            Event ev = view.history.get(i);
            if (ev.player != view.me) continue;
            myTurns++;
            if (ev.action.type == Action.Type.FIRE
                    && ev.fireResult == FireResult.MISS
                    && ev.action.row == action.row
                    && ev.action.col == action.col) {
                penalty += 0.65 / myTurns;
            }
        }
        return penalty;
    }

    private int getMaxAllowedDepth(BeliefState bs) {
        double stateCount = bs.getNbrOfStates();
        if (stateCount > DEEP_STATE_THRESHOLD) return 1;
        if (stateCount > 120_000)              return 3;
        if (stateCount > 20_000)               return 4;
        if (stateCount > 2_000)                return 5;
        if (stateCount > 300)                  return 6;
        return 8;
    }

    private List<Action> selectRootActions(BeliefState bs, boolean sonarAlive, int depth) {
        // From depth 2 onward, reuse the previous depth's ranked list and keep top ROOT_BRANCH_LIMIT
        if (depth >= 2 && prevRootOrder != null && !prevRootOrder.isEmpty()) {
            List<Action> ordered = new ArrayList<>(prevRootOrder);
            CacheEntry cached = cacheGet(bs, sonarAlive, null);
            if (cached != null && cached.bestAction != null && ordered.remove(cached.bestAction)) {
                ordered.add(0, cached.bestAction);
            }
            int minSonars = (bs.getNbrOfStates() > 30) ? MIN_ROOT_SONARS : 1;
            return shortlistWithSonarQuota(ordered, ROOT_BRANCH_LIMIT, minSonars);
        }

        List<Action> usable = filterUsableActions(bs, true);
        if (bs.getNbrOfStates() <= HUGE_STATE_THRESHOLD) {
            return usable;
        }

        // On huge belief states, keep all interior sonars plus only the top few highest-prob fires
        double[][] intactProb = bs.getIntactBoatProbabilities();
        List<Action> fireMoves = new ArrayList<>();
        List<Action> kept = new ArrayList<>();
        for (Action a : usable) {
            if (a.type == Action.Type.SONAR) kept.add(a);
            else fireMoves.add(a);
        }
        fireMoves.sort((a, b) -> Double.compare(intactProb[b.row][b.col], intactProb[a.row][a.col]));
        kept.addAll(fireMoves.subList(0, Math.min(HUGE_STATE_FIRES, fireMoves.size())));
        return kept;
    }

    // Drop already-hit cells, 0-prob fires, edge sonars, and repeated root attacks
    private List<Action> filterUsableActions(BeliefState bs, boolean isRoot) {
        double[][] intactProb = (bs.getNbrOfStates() <= 5_000) ? bs.getIntactBoatProbabilities() : null;
        Set<String> seenHere = (isRoot && bs.getNbrOfStates() <= 200_000)
            ? triedAttacks.get(bs)
            : null;

        List<Action> filtered = new ArrayList<>();
        for (Action a : bs.getAttacks()) {
            if (seenHere != null && seenHere.contains(actionKey(a))) continue;

            if (a.type == Action.Type.FIRE) {
                if (bs.isHit(a.row, a.col)) continue;
                if (intactProb != null && intactProb[a.row][a.col] <= 0.0) continue;
                filtered.add(a);
            } else {
                // Skip border sonars since shifting 1 cell inward always covers a strict superset
                if (a.row > 0 && a.row < GRID_SIZE - 1 && a.col > 0 && a.col < GRID_SIZE - 1) {
                    filtered.add(a);
                }
            }
        }

        // Fallback if anti-loop filtering eliminated all legal attacks
        if (filtered.isEmpty()) {
            if (seenHere != null) triedAttacks.remove(bs);
            return new ArrayList<>(bs.getAttacks());
        }
        return filtered;
    }

    // Keep top actions while reserving at least minSonars sonar scans
    private static List<Action> shortlistWithSonarQuota(List<Action> ordered, int limit, int minSonars) {
        if (ordered.size() <= limit) return ordered;

        List<Action> shortlist = new ArrayList<>(ordered.subList(0, limit));
        int sonarCount = 0;
        for (Action a : shortlist) {
            if (a.type == Action.Type.SONAR) sonarCount++;
        }

        // Pull the best remaining sonars into the tail of the shortlist, replacing weak fires
        int slot = limit - 1;
        for (int i = limit; i < ordered.size() && sonarCount < minSonars; i++) {
            Action cand = ordered.get(i);
            if (cand.type != Action.Type.SONAR) continue;
            while (slot >= 0 && shortlist.get(slot).type == Action.Type.SONAR) {
                slot--;
            }
            if (slot < 0) break;
            shortlist.set(slot--, cand);
            sonarCount++;
        }
        return shortlist;
    }

    // Leaf evaluation (negative turns remaining)

    private static int countHits(BeliefState bs) {
        int hitCount = 0;
        for (int r = 0; r < GRID_SIZE; r++) {
            for (int c = 0; c < GRID_SIZE; c++) {
                if (bs.isHit(r, c)) hitCount++;
            }
        }
        return hitCount;
    }

    private static double evalLeaf(boolean isWon, int hits, double nbrOfStates, boolean enemySonarAlive) {
        if (isWon) return 0.0;
        double entropyBits = Math.log(Math.max(nbrOfStates, 1.0)) / Math.log(2.0);
        return -((TOTAL_SHIP_CELLS - hits) + (entropyBits / INFO_GAIN_RATE))
            - (enemySonarAlive ? SONAR_PENALTY : 0.0);
    }

    private static double evalResultPercept(Result res, int idx, int parentScore, int parentHits, boolean enemySonarAlive) {
        if (res.isWon(idx)) return 0.0;
        int newHits = parentHits + (res.getScore(idx) > parentScore ? 1 : 0);
        return evalLeaf(false, newHits, res.getNbrOfStates(idx), enemySonarAlive);
    }

    private double attackValueFast(BeliefState bs, Action a, int parentScore, int parentHits, boolean sonarAlive) {
        Result res = bs.extendsBeliefStateFast(a);
        double expected = -1.0;
        // Sum probability-weighted leaf values across all percepts
        for (int i = 0; i < res.size(); i++) {
            double prob = res.getProbability(i);
            if (prob <= 0.0 || res.isWon(i)) continue;
            boolean aliveAfter = isEnemySonarAliveAfter(res, i, bs, sonarAlive);
            expected += prob * evalResultPercept(res, i, parentScore, parentHits, aliveAfter);
        }
        return expected;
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

    // Defense: safest silent move

    // Score each legal silent move on the opponent's danger heatmap
    private Action chooseSafestMove(GameView view, BeliefState oppBelief, Action bestAttack) {
        if (view == null || view.myBoard == null) return bestAttack;
        List<Action> legalMoves = view.myBoard.getMoves(bestAttack);
        if (legalMoves.size() <= 1) return bestAttack;

        // Predict how the opponent's belief evolves (skip predict if state space is too large)
        BeliefState oppNext = (oppBelief.getNbrOfStates() <= PREDICT_STATE_LIMIT)
            ? oppBelief.predict()
            : oppBelief;
        double[][] dangerMap = oppNext.getIntactBoatProbabilities();

        // Convert danger probabilities into a softmax heatmap over the grid
        double[][] heatmap = new double[GRID_SIZE][GRID_SIZE];
        double totalWeight = 0.0;
        for (int r = 0; r < GRID_SIZE; r++) {
            for (int c = 0; c < GRID_SIZE; c++) {
                heatmap[r][c] = Math.exp(HEATMAP_BETA * dangerMap[r][c]);
                totalWeight += heatmap[r][c];
            }
        }

        // Compare each candidate move against staying put (requiring a clear risk reduction)
        double stayRisk = computeBoardRisk(view.myBoard, heatmap, totalWeight);
        double bestRisk = stayRisk - MIN_RISK_DROP;
        Action chosen = bestAttack;

        for (int i = 1; i < legalMoves.size(); i++) {
            Action cand = legalMoves.get(i);
            double risk = computeBoardRisk(view.myBoard.afterMove(cand), heatmap, totalWeight);
            if (risk < bestRisk) {
                bestRisk = risk;
                chosen = cand;
            }
        }
        return chosen;
    }

    private double computeBoardRisk(Board board, double[][] heatmap, double totalWeight) {
        double totalRisk = 0.0;
        for (int b = 0; b < BOAT_COUNT; b++) {
            Ship ship = board.boat(b);
            if (ship.isSunk()) continue;

            // Give our sonar boat double protection weight
            double weight = ship.isSonarBoat() ? SONAR_PROTECTION : 1.0;
            for (int k = 0; k < ship.length(); k++) {
                if (ship.isDamaged(k)) continue;
                totalRisk += weight * (heatmap[ship.cellRow(k)][ship.cellCol(k)] / totalWeight);
            }
        }
        return totalRisk;
    }

    // Transposition cache and helpers

    private CacheEntry cacheGet(BeliefState state, boolean sonarAlive, Action activeBranch) {
        if (state.getNbrOfStates() > MAX_CACHE_SINGLE_STATES) return null;
        CacheEntry entry = cache.get(new CacheKey(state, sonarAlive));
        if (entry != null && activeBranch != null) {
            entry.touch(turnNumber, activeBranch);
        }
        return entry;
    }

    private void cachePut(BeliefState state, boolean sonarAlive, double value, Action bestAction, int depth, Action rootBranch) {
        double stateCount = state.getNbrOfStates();
        if (stateCount <= 0.0 || stateCount > MAX_CACHE_SINGLE_STATES) return;

        CacheKey key = new CacheKey(state, sonarAlive);
        CacheEntry existing = cache.get(key);
        if (existing != null && existing.depth > depth) {
            existing.touch(turnNumber, rootBranch);
            return;
        }
        if (existing == null) {
            cachedStateSum += stateCount;
        }

        // Keep firstRootBranch from this turn so shared transpositions remain linked
        CacheEntry entry = new CacheEntry(value, bestAction, depth, turnNumber, rootBranch);
        if (existing != null && existing.lastTurn == turnNumber && existing.firstRootBranch != null) {
            entry.firstRootBranch = existing.firstRootBranch;
        }
        cache.put(key, entry);

        // Evict oldest LRU entries if we exceed either the entry limit or total state cap
        if (cachedStateSum > MAX_CACHE_TOTAL_STATES || cache.size() > MAX_CACHE_ENTRIES) {
            Iterator<Map.Entry<CacheKey, CacheEntry>> it = cache.entrySet().iterator();
            while ((cachedStateSum > MAX_CACHE_TOTAL_STATES || cache.size() > MAX_CACHE_ENTRIES) && it.hasNext()) {
                Map.Entry<CacheKey, CacheEntry> oldest = it.next();
                if (oldest.getValue() == entry) continue;
                cachedStateSum -= oldest.getKey().state.getNbrOfStates();
                it.remove();
            }
            if (cachedStateSum < 0.0) cachedStateSum = 0.0;
        }
    }

    // Keep only cache entries from the root branch chosen this turn
    private void retainChosenBranchCache(Action chosenAttack) {
        if (chosenAttack == null || cache.isEmpty()) return;
        Action baseAttack = chosenAttack.withoutMove();

        Iterator<Map.Entry<CacheKey, CacheEntry>> it = cache.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<CacheKey, CacheEntry> e = it.next();
            if (!e.getValue().matchesBranch(turnNumber, baseAttack)) {
                cachedStateSum -= e.getKey().state.getNbrOfStates();
                it.remove();
            }
        }
        if (cachedStateSum < 0.0) cachedStateSum = 0.0;
    }

    private static Integer[] sortIndicesDesc(double[] values) {
        Integer[] order = new Integer[values.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Double.compare(values[b], values[a]));
        return order;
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

    /**
     * BONUS (inactive by default): Greedy / purely algorithmic version (no tree search).
     * Decides each turn directly from BeliefState probability grids:
     *  1. Opens with center sonar D4 on turn 1.
     *  2. Follows up on the highest-probability neighbor of any unsunk hit.
     *  3. Fires directly at the highest-probability cell if above the confidence threshold.
     *  4. Otherwise scans the interior 3x3 sonar window with maximum binary entropy.
     *  5. Shifts an intact ship only when a legal move lowers total board danger.
     */
    public static final class GreedyAI {

        private static final double FOLLOW_UP_CUTOFF = 0.45;
        private static final double EARLY_FIRE_CUTOFF = 0.62;
        private static final double LATE_FIRE_CUTOFF = 0.45;
        private static final int GREEDY_PLACEMENT_SAMPLES = 200;
        private static final double GREEDY_MIN_RISK_DROP = 0.02;
        private static final int[][] DIRS = { { -1, 0 }, { 1, 0 }, { 0, -1 }, { 0, 1 } };

        private int greedyTurn = 0;

        // Sample random placements, score by exposure and mobility, and pick from top 10%
        public Placement placeBoats(Config cfg, Random rnd) {
            double[][] priorProb = BeliefState.initial(cfg).getBoatProbabilities();
            List<Placement> candidates = new ArrayList<>();
            List<Double> scores = new ArrayList<>();

            for (int s = 0; s < GREEDY_PLACEMENT_SAMPLES; s++) {
                Placement layout = Placement.random(cfg, rnd);
                if (layout.check(cfg) != null) continue;

                Board board = Board.fromPlacement(cfg, layout);

                int mobility = 0;
                for (int b = 0; b < BOAT_COUNT; b++) {
                    if (board.canMove(b, 1)) mobility++;
                    if (board.canMove(b, -1)) mobility++;
                }
                if (mobility < 5) continue;

                double risk = 0.0;
                for (int b = 0; b < BOAT_COUNT; b++) {
                    Ship ship = board.boat(b);
                    for (int k = 0; k < ship.length(); k++) {
                        int r = ship.cellRow(k);
                        int c = ship.cellCol(k);
                        risk += priorProb[r][c];
                        if (r >= 2 && r <= 4 && c >= 2 && c <= 4) risk += 0.22;

                        for (int dr = -1; dr <= 1; dr++) {
                            for (int dc = -1; dc <= 1; dc++) {
                                if ((dr == 0 && dc == 0) || !board.inside(r + dr, c + dc)) continue;
                                Ship neighbor = board.shipAt(r + dr, c + dc);
                                if (neighbor != null && neighbor != ship) risk += 0.15;
                            }
                        }
                    }
                }
                risk -= 0.02 * mobility;

                candidates.add(layout);
                scores.add(risk);
            }

            if (candidates.isEmpty()) return Placement.random(cfg, rnd);

            Integer[] order = new Integer[candidates.size()];
            for (int i = 0; i < order.length; i++) order[i] = i;
            Arrays.sort(order, (a, b) -> Double.compare(scores.get(a), scores.get(b)));

            int poolSize = Math.max(1, order.length / 10);
            return candidates.get(order[rnd.nextInt(poolSize)]);
        }

        // Pick an attack directly from belief probabilities, then attach the safest silent move
        public Action findNextMove(GameView view, BeliefState myBelief, BeliefState oppBelief) {
            greedyTurn++;
            if (myBelief.isWon() || myBelief.getNbrOfStates() <= 0) {
                return myBelief.getAttacks().get(0);
            }

            boolean mySonarAlive = myBelief.isSonarAvailable();
            boolean enemySonarAlive = oppBelief.isSonarAvailable();

            if (greedyTurn == 1 && mySonarAlive) {
                return chooseGreedyMove(view, oppBelief, Action.sonar(3, 3));
            }

            double[][] intactProb = myBelief.getIntactBoatProbabilities();
            double[][] boatProb = myBelief.getBoatProbabilities();
            double[][] sonarProb = enemySonarAlive ? myBelief.getSonarBoatProbabilities() : new double[GRID_SIZE][GRID_SIZE];
            boolean[][] sunkMask = buildSunkMask(view);

            Action attack = chooseGreedyAttack(view, myBelief, intactProb, boatProb, sonarProb, sunkMask, mySonarAlive, enemySonarAlive);
            return chooseGreedyMove(view, oppBelief, attack);
        }

        // Follow up hits -> high-confidence fire -> entropy sonar -> best fire
        private Action chooseGreedyAttack(
            GameView view, BeliefState bs,
            double[][] intactProb, double[][] boatProb, double[][] sonarProb,
            boolean[][] sunkMask, boolean mySonarAlive, boolean enemySonarAlive
        ) {
            Action hitFollowUp = findBestHitNeighbor(view, bs, intactProb, sonarProb, sunkMask, enemySonarAlive);
            if (hitFollowUp != null) return hitFollowUp;

            Action bestFire = null;
            double bestFireScore = Double.NEGATIVE_INFINITY;
            for (int r = 0; r < GRID_SIZE; r++) {
                for (int c = 0; c < GRID_SIZE; c++) {
                    if (bs.isHit(r, c) || intactProb[r][c] <= 0.0) continue;
                    double score = intactProb[r][c]
                        + (enemySonarAlive ? 0.50 * sonarProb[r][c] : 0.0)
                        - repeatMissPenalty(view, r, c);
                    if (score > bestFireScore) {
                        bestFireScore = score;
                        bestFire = Action.fire(r, c);
                    }
                }
            }

            double fireCutoff = !mySonarAlive ? 0.0
                : (bs.getNbrOfStates() > 10_000 ? EARLY_FIRE_CUTOFF : LATE_FIRE_CUTOFF);
            if (bestFire != null && bestFireScore >= fireCutoff) {
                return bestFire;
            }

            if (mySonarAlive) {
                Action bestSonar = findBestSonar(view, bs, boatProb, sonarProb, sunkMask, enemySonarAlive);
                if (bestSonar != null) return bestSonar;
            }

            return (bestFire != null) ? bestFire : bs.getAttacks().get(0);
        }

        // Pick the highest-probability orthogonal neighbor of any unsunk hit
        private Action findBestHitNeighbor(
            GameView view, BeliefState bs, double[][] intactProb, double[][] sonarProb,
            boolean[][] sunkMask, boolean enemySonarAlive
        ) {
            Action best = null;
            double bestScore = FOLLOW_UP_CUTOFF;

            for (int r = 0; r < GRID_SIZE; r++) {
                for (int c = 0; c < GRID_SIZE; c++) {
                    if (!bs.isHit(r, c) || sunkMask[r][c]) continue;

                    boolean horiz = isUnsunkHit(bs, sunkMask, r, c - 1) || isUnsunkHit(bs, sunkMask, r, c + 1);
                    boolean vert = isUnsunkHit(bs, sunkMask, r - 1, c) || isUnsunkHit(bs, sunkMask, r + 1, c);

                    for (int[] d : DIRS) {
                        int nr = r + d[0], nc = c + d[1];
                        if (!inside(nr, nc) || bs.isHit(nr, nc) || intactProb[nr][nc] <= 0.0) continue;

                        double score = intactProb[nr][nc]
                            + (enemySonarAlive ? 0.45 * sonarProb[nr][nc] : 0.0)
                            - repeatMissPenalty(view, nr, nc);

                        if ((horiz && d[0] == 0) || (vert && d[1] == 0)) {
                            score += 0.08;
                        }

                        if (score > bestScore) {
                            bestScore = score;
                            best = Action.fire(nr, nc);
                        }
                    }
                }
            }
            return best;
        }

        // Pick the interior 3x3 sonar center with maximum binary entropy over unhit cells
        private Action findBestSonar(
            GameView view, BeliefState bs, double[][] boatProb, double[][] sonarProb,
            boolean[][] sunkMask, boolean enemySonarAlive
        ) {
            Action best = null;
            double maxEntropy = 0.30;

            for (int r = 1; r < GRID_SIZE - 1; r++) {
                for (int c = 1; c < GRID_SIZE - 1; c++) {
                    double entropy = 0.0;
                    for (int dr = -1; dr <= 1; dr++) {
                        for (int dc = -1; dc <= 1; dc++) {
                            int nr = r + dr, nc = c + dc;
                            if (sunkMask[nr][nc] || bs.isHit(nr, nc)) continue;
                            entropy += binaryEntropy(boatProb[nr][nc]);
                            if (enemySonarAlive) {
                                entropy += 0.35 * binaryEntropy(sonarProb[nr][nc]);
                            }
                        }
                    }

                    if (recentlySonared(view, r, c)) {
                        entropy *= 0.40;
                    }

                    if (entropy > maxEntropy) {
                        maxEntropy = entropy;
                        best = Action.sonar(r, c);
                    }
                }
            }
            return best;
        }

        // Move a ship silently only if total danger drops by at least GREEDY_MIN_RISK_DROP
        private Action chooseGreedyMove(GameView view, BeliefState oppBelief, Action bestAttack) {
            if (view == null || view.myBoard == null) return bestAttack;
            List<Action> moves = view.myBoard.getMoves(bestAttack);
            if (moves.size() <= 1) return bestAttack;

            BeliefState oppNext = (oppBelief.getNbrOfStates() <= PREDICT_STATE_LIMIT)
                ? oppBelief.predict()
                : oppBelief;
            double[][] danger = oppNext.getIntactBoatProbabilities();

            double bestRisk = boardDanger(view.myBoard, danger) - GREEDY_MIN_RISK_DROP;
            Action chosen = bestAttack;

            for (int i = 1; i < moves.size(); i++) {
                Action cand = moves.get(i);
                double risk = boardDanger(view.myBoard.afterMove(cand), danger);
                if (risk < bestRisk) {
                    bestRisk = risk;
                    chosen = cand;
                }
            }
            return chosen;
        }

        private double boardDanger(Board board, double[][] danger) {
            double total = 0.0;
            for (int b = 0; b < BOAT_COUNT; b++) {
                Ship ship = board.boat(b);
                if (ship.isSunk()) continue;
                double weight = ship.isSonarBoat() ? SONAR_PROTECTION : 1.0;
                for (int k = 0; k < ship.length(); k++) {
                    if (!ship.isDamaged(k)) {
                        total += weight * danger[ship.cellRow(k)][ship.cellCol(k)];
                    }
                }
            }
            return total;
        }

        private static boolean[][] buildSunkMask(GameView view) {
            boolean[][] sunk = new boolean[GRID_SIZE][GRID_SIZE];
            if (view == null || view.history == null) return sunk;
            for (Event ev : view.history) {
                if (ev.player == view.me && ev.sunkCells != null) {
                    for (int[] cell : ev.sunkCells) {
                        sunk[cell[0]][cell[1]] = true;
                    }
                }
            }
            return sunk;
        }

        private static double repeatMissPenalty(GameView view, int r, int c) {
            if (view == null || view.history == null) return 0.0;
            double penalty = 0.0;
            int myTurns = 0;
            for (int i = view.history.size() - 1; i >= 0 && myTurns < 4; i--) {
                Event ev = view.history.get(i);
                if (ev.player != view.me) continue;
                myTurns++;
                if (ev.action.type == Action.Type.FIRE
                        && ev.fireResult == FireResult.MISS
                        && ev.action.row == r && ev.action.col == c) {
                    penalty += 0.35 / myTurns;
                }
            }
            return penalty;
        }

        private static boolean recentlySonared(GameView view, int r, int c) {
            if (view == null || view.history == null) return false;
            int myTurns = 0;
            for (int i = view.history.size() - 1; i >= 0 && myTurns < 3; i--) {
                Event ev = view.history.get(i);
                if (ev.player != view.me) continue;
                myTurns++;
                if (ev.action.type == Action.Type.SONAR && ev.action.row == r && ev.action.col == c) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isUnsunkHit(BeliefState bs, boolean[][] sunkMask, int r, int c) {
            return inside(r, c) && bs.isHit(r, c) && !sunkMask[r][c];
        }

        private static double binaryEntropy(double p) {
            if (p <= 1e-9 || p >= 1.0 - 1e-9) return 0.0;
            return -(p * Math.log(p) + (1.0 - p) * Math.log(1.0 - p)) / Math.log(2.0);
        }

        private static boolean inside(int r, int c) {
            return r >= 0 && r < GRID_SIZE && c >= 0 && c < GRID_SIZE;
        }
    }
}
