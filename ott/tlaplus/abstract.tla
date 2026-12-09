---- MODULE abstract ----
EXTENDS TLC, Naturals, FiniteSets, Sequences


(*
Num grafo não direcionado existem dois tipos de nós: preto e cinzento.
Os pesos das arestas são conhecidos.
O objetivo do algoritmo é que cada nó consiga determinar o caminho mais curto até um nó preto.
Os nós pretos inundam o grafo periodicamente; nós podem morrer e os pesos
das arestas podem mudar.

Este módulo tem duas camadas:
  1. A camada matemática (constantes + definições): descreve o grafo e o que
     significa "caminho mais curto até um nó preto" (o oráculo BestPaths).
  2. O contrato e o algoritmo (variáveis + flood/falhas + propriedade):
     o que o algoritmo faz e o que tem de garantir.

O algoritmo (flood + falhas, Init/Next/Spec) está no fim do módulo.

Mecanismo pretendido (alinhado com os requisitos do TP2 e com as notas do
professor sobre a periodicidade do flood):
  - Os nós pretos inundam o grafo periodicamente. Em cada ronda cada nó
    RECALCULA a partir da informação ATUAL dos vizinhos (não guarda o
    "melhor de sempre"), para que as distâncias possam piorar de volta à
    verdade quando um nó preto morre ou um peso muda.
  - Falhas a tolerar: morte de nós (a cor "branca" é a variável alive),
    regresso/junção de nós (JoinNode), falha de aresta (EdgeFault: o peso
    da aresta passa a MaxWeight) e restauro (HealEdge: o peso volta ao
    configurado). Para o TLC as falhas de nós e de arestas são limitadas
    por orçamentos separados: MaxNodeFaults (gasto pela variável
    nodeFaults) e MaxEdgeFaults (gasto pela variável edgeFaults).
  - O oráculo (BestPaths/MinDist) avalia contra os valores ATUAIS de alive
    e weights: o oráculo partilha o modelo de falhas, senão nenhuma rota
    real conseguida satisfazê-lo.
  - Propriedade alvo: Property == <>[] PostCondition — os orçamentos
    tornam "as falhas param" automático, logo a convergência é
    incondicional.
  - NodeIDs/BlackNodes/Edges são CONSTANTES declaradas ligadas no .cfg a
    definições com "<-" (o parser do .cfg não aceita records como valores);
    outra instância = outro .cfg.
  - MinDist devolve Infinity quando não há caminho (nó inalcançável) —
    é isso que acontece quando um nó preto morre.
*)
\* ---------------- Static graph (constants: never change during a run) ----
CONSTANTS
    \* Ids of all nodes; ids of the black (streamer) nodes; the weighted
    \* edges (shape: EdgeType below). The .cfg binds them to one of the
    \* instance definitions (NodeIDs6 / Edges6 here, or a smaller one).
    NodeIDs,
         BlackNodes,
         Edges,
    \* Fault budgets per behaviour (verification bounds, not system
    \* state): node faults (kill/join) spend nodeFaults; edge faults
    \* (weight jumps to MaxWeight) spend edgeFaults.
         MaxNodeFaults,
         MaxEdgeFaults


\* --- The 6-node default instance (what abstract.cfg binds the constants
\* --- to).
NodeIDs6 == { 1, 2, 3, 4, 5, 6 }
BlackNodes6 == { 1, 6 }
Edges6 ==
  { [ from |-> 1, to |-> 2, w |-> 1 ],
    [ from |-> 2, to |-> 3, w |-> 1 ],
    [ from |-> 2, to |-> 4, w |-> 1 ],
    [ from |-> 3, to |-> 4, w |-> 1 ],
    [ from |-> 3, to |-> 5, w |-> 1 ],
    [ from |-> 4, to |-> 5, w |-> 1 ],
    [ from |-> 5, to |-> 6, w |-> 1 ] }

\* --- A 3-node line instance, for the convergence property check (the
\* --- liveness state space is smaller there).
NodeIDs3 == { 1, 2, 3 }
BlackNodes3 == { 3 }
Edges3 ==
  { [ from |-> 1, to |-> 2, w |-> 1 ],
    [ from |-> 2, to |-> 3, w |-> 1 ] }

WeightRange == { 1, 2, 3 }

\* The heaviest weight an edge can carry — where EdgeFault pushes it.
MaxWeight == CHOOSE w \in WeightRange: \A x \in WeightRange: w >= x

EdgeType == [from:NodeIDs, to:NodeIDs, w:WeightRange ]

\* The constants must be well-formed for the definitions below to make sense.
ASSUME /\ BlackNodes \subseteq NodeIDs
       /\ \A e \in Edges: /\ { e.from, e.to } \subseteq NodeIDs
                          /\ e.from # e.to
                          /\ e.w \in WeightRange
       /\ MaxNodeFaults \in Nat /\ MaxEdgeFaults \in Nat

Color(n) == IF n \in BlackNodes THEN "black" ELSE "grey"

IsEdge(a, b) == \E e \in Edges: { a, b } = { e.from, e.to }

\* Undirected edges as 2-element sets — the domain of the weights variable.
EdgeSet == { { e.from, e.to } : e \in Edges }


\* ---------------- Mutable state (variables) -------------------------------
\* paths[n]   : the path node n currently believes best; <<>> = "no route".
\* alive[n]   : FALSE is the "white"/dead node (cannot forward or receive).
\* weights[e] : CURRENT weight of undirected edge e \in EdgeSet.
\* nodeFaults : remaining node-fault budget (kill/join). A MODELING
\*              ARTIFACT for TLC, not system state.
\* edgeFaults : remaining edge-fault budget (weight -> MaxWeight). A
\*              MODELING ARTIFACT for TLC, not system state.
\* Both bound the adversary: faults provably stop once spent, so the
\* convergence claim needs no "faults eventually stop" antecedent.
\* NOTE: there is no `dist` variable — a node's believed distance is
\* derivable from its stored path (PathW), so storing both would only
\* add a consistency obligation.
VARIABLES paths, alive, weights, nodeFaults, edgeFaults

\* Sentinel meaning "no path exists". Must exceed every real path weight:
\* a simple path has at most MaxLen - 1 edges of weight at most 3, and
\* 1000 is comfortably above that.
Infinity == 1000


\* ------------- Shortest-path definitions (the "oracle") -------------------
\* These read the CURRENT alive and weights — the oracle shares the fault
\* model of the algorithm, so it stays meaningful after KillNode/EdgeFault.

MaxLen == Cardinality(NodeIDs)

Seqs == UNION {[1 .. k -> NodeIDs]: k \in 1 .. MaxLen}

IsPath(s) ==
  /\ \A i, j \in 1 .. Len(s): i < j => s[i] # s[j]
  /\ \A i \in 1 .. Len(s) - 1: IsEdge(s[i], s[i + 1])

\* A path is only usable if every node on it is alive: dead intermediates
\* cannot forward, a dead destination cannot receive.
UsablePath(s) == \A i \in 1 .. Len(s): alive[s[i]]

\* Weight of the (unique) edge between a and b under the CURRENT weights.
\* Only call when IsEdge(a, b): weights[{a, b}] has no value otherwise.
EdgeW(a, b) == weights[ { a, b } ]

RECURSIVE PathW(_)
PathW(s) == IF Len(s) <= 1 THEN 0 ELSE EdgeW(s[1], s[2]) + PathW(Tail(s))

PathsToBlack(v) == {s \in Seqs: /\ IsPath(s)
    /\ UsablePath(s)
    /\ s[1] = v
    /\ s[Len(s)] \in BlackNodes}

\* Minimum of a non-empty set of numbers. CHOOSE is deterministic here:
\* the minimum VALUE is unique even when several elements attain it.
MinOf(S) == CHOOSE x \in S : \A y \in S : x <= y

MinDist(v) ==
  IF PathsToBlack(v) = {}
  THEN Infinity
  ELSE MinOf({PathW(s): s \in PathsToBlack(v)})

BestPaths(v) == {s \in PathsToBlack(v): PathW(s) = MinDist(v)}


\* ---------------- Types ----------------------------------------------------
PathValues == Seqs \union { <<>> }

TypeOK ==
  /\ paths \in [NodeIDs -> PathValues]
  /\ alive \in [NodeIDs -> BOOLEAN]
  /\ weights \in [EdgeSet -> WeightRange]
  /\ nodeFaults \in 0 .. MaxNodeFaults
  /\ edgeFaults \in 0 .. MaxEdgeFaults


\* ---------------- The contract --------------------------------------------
\* The goal state. In a periodic system this is NOT an invariant — it is
\* the state the system must REACH after faults, and keep while faults
\* stay away:
\*  - dead nodes' stored entries do not matter (they act on nothing);
\*  - an alive node with no usable route at all is correct when it reports
\*    "no route" (<<>>) — otherwise the goal would be unsatisfiable when
\*    every streamer dies.
PostCondition ==
  \A n \in NodeIDs: alive[n] =>
    IF MinDist(n) = Infinity
    THEN paths[n] = <<>>
    ELSE paths[n] \in BestPaths(n)


\* ---------------- The algorithm (periodic flood + faults) ----------------

\* The weight an edge carries in the configuration (its Edges record) —
\* what HealEdge restores.
ConfiguredWeight(e) == (CHOOSE r \in Edges: {r.from, r.to} = e).w

\* All neighbours of n (undirected graph).
Neighbours(n) == { m \in NodeIDs : m # n /\ IsEdge(n, m) }

\* The valid candidates for grey node n: one-hop extensions <<n>> \o
\* paths[m] of a neighbour m that are usable simple paths ending at a
\* black node. The full validity check on s is essential: a neighbour's
\* stored path may still contain a node that died (stale until its own
\* next Flood), and Flood must never copy such garbage.
Candidates(n) ==
  { s \in { <<n>> \o paths[m] : m \in Neighbours(n) } :
      /\ IsPath(s)
      /\ UsablePath(s)
      /\ s[Len(s)] \in BlackNodes }

\* The flood recompute for grey node n: among the valid candidates take
\* the min-weight one. TIES are broken by the smallest offering
\* neighbour pid — s[2] IS that neighbour (every valid path starts at
\* its own node, so paths[m][1] = m), and winners always have length >=
\* 2 (a lone <<n>> does not end at a black node for grey n). The
\* tie-break must be specified: CHOOSE alone is arbitrary and the spec
\* must not depend on TLC's internal ordering.
BestCandidate(n) ==
  LET cands == Candidates(n)
  IN IF cands = {}
     THEN << >>
     ELSE LET bestW == MinOf({ PathW(s) : s \in cands })
              winners == { s \in cands : PathW(s) = bestW }
          IN CHOOSE s \in winners : \A t \in winners : s[2] <= t[2]

\* One periodic recompute of node n. Black nodes are the anchors
\* (distance 0: the path is themselves); grey nodes REPLACE their belief
\* with BestCandidate(n) — never min(old, new): improvement-only is
\* what makes count-to-infinity possible.
Flood(n) ==
  /\ alive[n]
  /\ paths' = [paths EXCEPT ![n] = IF Color(n) = "black" THEN <<n>> ELSE BestCandidate(n)]
  /\ alive' = alive /\ weights' = weights
  /\ nodeFaults' = nodeFaults /\ edgeFaults' = edgeFaults

\* ---- faults (each spends its budget; never fair) ----

\* Node death: the node stops acting; its own entry is cleared (tidy —
\* it also keeps ValidPaths trivially true for the dead node).
KillNode(n) ==
  /\ alive[n] /\ nodeFaults > 0
  /\ alive' = [alive EXCEPT ![n] = FALSE]
  /\ paths' = [paths EXCEPT ![n] = << >>]
  /\ nodeFaults' = nodeFaults - 1
  /\ weights' = weights /\ edgeFaults' = edgeFaults

\* Node return/join: a crashed process loses memory, so it comes back
\* FRESH (empty entry) and learns from the next floods. Immediate —
\* any k-round delay is implementation narrative, not correctness.
JoinNode(n) ==
  /\ ~alive[n] /\ nodeFaults > 0
  /\ alive' = [alive EXCEPT ![n] = TRUE]
  /\ paths' = [paths EXCEPT ![n] = << >>]
  /\ nodeFaults' = nodeFaults - 1
  /\ weights' = weights /\ edgeFaults' = edgeFaults

\* Edge fault: the weight jumps to the worst possible (congestion /
\* added latency). Only worsens.
EdgeFault(e) ==
  /\ edgeFaults > 0 /\ weights[e] # MaxWeight
  /\ weights' = [weights EXCEPT ![e] = MaxWeight]
  /\ edgeFaults' = edgeFaults - 1
  /\ alive' = alive /\ paths' = paths /\ nodeFaults' = nodeFaults

\* Restoration: the edge goes back to its configured weight. FREE (no
\* budget): it is only enabled on a perturbed edge, and re-perturbing
\* costs budget — so the total number of heals is bounded by the number
\* of edge faults, and faults still provably stop.
HealEdge(e) ==
  /\ weights[e] # ConfiguredWeight(e)
  /\ weights' = [weights EXCEPT ![e] = ConfiguredWeight(e)]
  /\ alive' = alive /\ paths' = paths
  /\ nodeFaults' = nodeFaults /\ edgeFaults' = edgeFaults

\* ---- behaviour ----

\* Clean start: everyone alive, configured weights, anchors fresh,
\* relays with no route yet.
Init ==
  /\ alive = [ n \in NodeIDs |-> TRUE ]
  /\ weights = [ e \in EdgeSet |-> ConfiguredWeight(e) ]
  /\ paths = [ n \in NodeIDs |-> IF n \in BlackNodes THEN <<n>> ELSE << >> ]
  /\ nodeFaults = MaxNodeFaults
  /\ edgeFaults = MaxEdgeFaults

Next ==
  \/ \E n \in NodeIDs : Flood(n) \/ KillNode(n) \/ JoinNode(n)
  \/ \E e \in EdgeSet : EdgeFault(e) \/ HealEdge(e)

vars == << paths, alive, weights, nodeFaults, edgeFaults >>

\* Fairness: every alive node floods infinitely often (the periodicity);
\* faults are the adversary — bounded, never fair.
Fairness == \A n \in NodeIDs : WF_vars(Flood(n))

Spec == Init /\ [][Next]_vars /\ Fairness

\* Always-hold structural safety: every stored path is a simple path
\* from its own node ending at a black node. (A fault can leave dead
\* nodes ON a path — ValidPaths does not care; the next Flood drops
\* them.)
ValidPaths ==
  \A n \in NodeIDs :
    \/ paths[n] = << >>
    \/ /\ IsPath(paths[n])
       /\ paths[n][1] = n
       /\ paths[n][Len(paths[n])] \in BlackNodes

\* The goal claim: faults are bounded (budgets), floods are fair, so
\* eventually — and forever after — every alive node holds a correct
\* route (or correctly reports none).
Property == <>[] PostCondition

====
