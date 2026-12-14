# Sonar Battleship AI

An AI for a variant of Battleship with **silent moves and sonars**, written in Java. It plays by searching a game tree under partial information, with a time limit of 5 seconds per action.

It was developed as a university project (Artificial Intelligence).

> The game engine, the GUI, the belief state classes (`battleship.engine`, `battleship.belief`, `battleship.gui`) and the opponents (`BasicAI`, `RandomAI`) were provided with the course. **My work is `src/battleship/players/AI.java`.**

It needs Java 11 or later and no external library.

## Running it

From a terminal, at the root of the project:

```
javac -d bin $(find src -name "*.java")
java -cp bin battleship.Main
```

On Windows (PowerShell), compile with: `javac -d bin (Get-ChildItem -Recurse src -Filter *.java).FullName`

In the game window, choose **Game → New game**, then select `AI` as a player. The other players are `Human`, `BasicAI` (a simple rule-based opponent) and `RandomAI`.

To play many games between two AIs without any display (here 100 games of my AI against `BasicAI`):

```
java -cp bin battleship.Arena AI BasicAI 100
```

It reports the results and the time taken by the AI (mean, standard deviation, median, maximum, and number of actions over the time limit).

## The game

- Each player hides on a 7×7 grid a fleet (lengths 4, 3 and 2) and a **sonar boat** (length 2).
- On his turn, a player **may** move one of his undamaged boats one square along its axis (the move is **silent**: the opponent never learns about it), then **must** either fire a rocket at a square, or launch a sonar on a square, which shows which squares of the 3×3 area hold a boat.
- A damaged boat can no longer move. A player can use his sonar as long as his sonar boat is afloat.
- A player wins by sinking all the enemy boats. After 200 actions, the higher score wins.

The AI does not know where the enemy boats are, and does not see the enemy moves. It has to reason on a **belief state**: the set of all the boards that are still compatible with what it has observed.

## How the AI plays

### 1. Search: iterative Expectimax

The game is modelled as an AND-OR tree:

- **OR nodes**: the AI chooses an attack (rocket or sonar) that maximizes the expected value.
- **Chance nodes**: the AI averages over every possible result of the attack (miss, hit, sunk, sonar readings), weighted by its exact probability in the belief state.

The search is **iterative**: it uses an explicit stack instead of recursion, so it can stop immediately when the time budget runs out. It deepens step by step and always keeps the best action of the last completed depth. Between two of its turns, it also simulates the possible silent moves of the opponent (`BeliefState.predict()`).

The maximum depth depends on the number of boards still possible: depth 1 above 600,000 boards, 3 above 120,000, 4 above 20,000, 5 above 2,000, 6 above 300, and 8 below. The time budget is 3.5 seconds, under the 5 seconds limit.

### 2. Evaluation function

At the leaves, the value is the estimated **number of turns left**, negated:

```
-((11 - hits) + log2(nStates) / 3.6) - (enemy sonar alive ? 0.6 : 0)
```

- `11 - hits` is the number of boat squares left to hit;
- `log2(nStates) / 3.6` is the uncertainty left (about 3.6 bits are cleared per turn);
- keeping the enemy sonar boat alive costs an extra 0.6 turn.

A won position is worth 0. A small bonus encourages firing on squares likely to hold the enemy sonar boat.

### 3. Pruning and move ordering

- **Lossless pruning:** every value is at most 0, so a chance node stops as soon as its running sum falls below the best alternative already found.
- **Most likely results first**, so this pruning triggers early.
- **Rare results** (probability under 0.5%) are evaluated directly as leaves, with a penalty.
- **Useless attacks are removed:** squares already hit, rockets that cannot hit anything, sonars on the border (a sonar one square inward always covers more), and attacks already tried from the same belief state.
- **Shortlist:** inner nodes rank all attacks with a fast one-step evaluation and keep only the best 4, while keeping at least 2 sonars when the uncertainty is high. The root keeps the best 12.

### 4. Transposition cache

An LRU cache stores the value of the belief states already searched, so equivalent positions are not searched twice. It is bounded in number of entries and in total number of boards, to avoid running out of memory. At the end of each turn, only the entries of the chosen branch are kept, so the next turn starts from a deeper search.

### 5. Opening

On the first turn, when the number of possible boards is huge, the AI launches a sonar on the center of the grid (D4), which covers the largest area.

### 6. Defense

- **Placement:** the AI samples 400 random fleet placements, rejects the ones where the boats cannot move, and scores the others. It penalizes squares that are likely targets, the 3×3 center zone, boats touching each other, and dense 3×3 areas that a sonar would reveal. It picks randomly among the best 10%.
- **Silent moves:** the AI predicts what the opponent believes about its board, builds a danger map from it, and moves a boat only if this lowers the risk of being hit by a clear margin. The sonar boat counts twice as much, because losing it makes the AI blind.

## Results

100 games against `BasicAI` (`java -cp bin battleship.Arena AI BasicAI 100`):

| Wins | Losses | Draws | Mean time per action | Actions over 5 s |
| ---- | ------ | ----- | -------------------- | ---------------- |
| 97 | 3 | 0 | 1583,3 ms | 0 |

## Code layout

| Package / file | Content |
| -------------- | ------- |
| `battleship.players.AI` | **My AI**: the search, the evaluation, the placement and the silent moves |
| `battleship.players` | `AIPlayer`, `BasicAI`, `RandomAI`, `TimeStats` (provided) |
| `battleship.engine` | The rules of the game (provided) |
| `battleship.belief` | Belief states (provided) |
| `battleship.gui` | The game window (provided) |
| `battleship` | `Main` (game window) and `Arena` (many games without display) (provided) |

## Author

Théo Zoghbi: [github.com/theozvill](https://github.com/theozvill)