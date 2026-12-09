---- MODULE abstract ----
EXTENDS TLC, Naturals, FiniteSets, Sequences


(*
Num grafo não direcionado existem dois tipos de nós: preto e cinzento.
Os pesos das arestas são conhecidos.
O objetivo do algoritmo é que cada nó consiga determinar o caminho mais curto até um nó preto.
Os nós pretos inundam o grafo periodicamente; nós podem morrer e os pesos
das arestas podem mudar.

Mecanismo pretendido (alinhado com os requisitos do TP2 e com as notas do
professor sobre a periodicidade do flood):
  - Os nós pretos inundam o grafo periodicamente. Em cada ronda cada nó
    RECALCULA a partir da informação ATUAL dos vizinhos (não guarda o
    "melhor de sempre"), para que as distâncias possam piorar de volta à
    verdade quando um nó preto morre ou um peso muda.
  - Falhas a tolerar: morte de nós (a cor "branca" é a variável alive),
    regresso/junção de nós (JoinNode) e falhas de aresta (EdgeFault: o
    peso da aresta passa a MaxWeight). Para o TLC as falhas são
    limitadas por orçamentos separados: MaxNodeFaults (gasto pela
    variável nodeFaults) e MaxEdgeFaults (gasto pela variável edgeFaults).
  - O oráculo (BestPaths/MinDist) avalia contra os valores ATUAIS de alive
    e weights: o oráculo partilha o modelo de falhas, senão nenhuma rota
    real conseguida satisfazê-lo.
  - Propriedade alvo: convergência condicional — ver TODO no fim.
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
\* --- to). The refinements will define smaller instances the same way.
NodeIDs6 == { 1, 2, 3, 4, 5, 6 }
BlackNodes6 == { 1, 6 }
Edges6 ==
  { [ from |-> 1, to |-> 2, w |-> 1 ],
    [ from |-> 2, to |-> 3, w |-> 1 ],
    [ from |-> 2, to |-> 4, w |-> 1 ],
    [ from |-> 3, to |-> 4, w |-> 1 ],
    [ from |-> 3, to |-> 5, w |-> 1 ],
    [ from |-> 4, to |-> 5, w |-> 1 ],
    [ from |-> 5, to |-> 6, w |-> 1 ]
  }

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
\* paths[n]   : the path node n currently believes best; <<>> = "none yet".
\* alive[n]   : FALSE is the "white"/dead node (cannot forward or receive).
\* weights[e] : CURRENT weight of undirected edge e \in EdgeSet.
\* nodeFaults : remaining node-fault budget (kill/join). A MODELING
\*              ARTIFACT for TLC, not system state.
\* edgeFaults : remaining edge-fault budget (weight -> MaxWeight). A
\*              MODELING ARTIFACT for TLC, not system state.
\* Both bound the adversary: faults provably stop once spent, so the
\* convergence claim needs no "faults eventually stop" antecedent.
VARIABLES paths, alive, weights, nodeFaults, edgeFaults

\* Sentinel meaning "no path exists". Must exceed every real path weight:
\* a simple path has at most MaxLen - 1 edges of weight at most 3, and
\* 1000 is comfortably above that.
Infinity == 1000


\* ------------- Shortest-path definitions (the "oracle") -------------------
\* These read the CURRENT alive and weights — the oracle shares the fault
\* model of the algorithm, so it stays meaningful after KillNode/ChangeWeight.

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

MinDist(v) ==
  IF PathsToBlack(v) = {}
  THEN Infinity
  ELSE LET W == {PathW(s): s \in PathsToBlack(v)}
    IN CHOOSE w \in W: \A x \in W: w <= x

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


\* TODO (algorithm workstream): periodic flood + faults. Add the variable
\*   dist : believed distance of each node (Nat \union {Infinity})
\* and the actions:
\*   Flood(n) : node n RECOMPUTES from the CURRENT info of its alive
\*              neighbours — REPLACEMENT, never improvement-only
\*              (min(old, new) keeps stale-good values alive: the classic
\*              count-to-infinity). A candidate is a one-hop extension
\*              s == <<n>> \o paths[m] of an alive neighbour m, and is
\*              VALID only if s is a usable simple path ending at an
\*              alive black node (IsPath(s) /\ UsablePath(s)). Take the
\*              min-weight valid candidate; if there is NONE, take
\*              dist[n] = Infinity and paths[n] = <<>>. A black node just
\*              re-derives dist[n] = 0 and paths[n] = <<n>>.
\*              Saturation: Infinity + w = Infinity.
\*   KillNode(n)     : node fault (alive[n] /\ nodeFaults > 0):
\*                     alive'[n] = FALSE, nodeFaults' = nodeFaults - 1;
\*                     clearing the node's own entry is optional but tidy.
\*   JoinNode(n)     : node fault (~alive[n] /\ nodeFaults > 0):
\*                     alive'[n] = TRUE, nodeFaults' = nodeFaults - 1,
\*                     and a FRESH local state — a crashed process loses
\*                     memory: paths'[n] = <<>>, dist'[n] = Infinity.
\*                     Immediate, no k-round delay (the delay is an
\*                     implementation narrative, not a correctness
\*                     concern).
\*   EdgeFault(e)    : edge fault (edgeFaults > 0 /\ weights[e] # MaxWeight):
\*                     weights' = [weights EXCEPT ![e] = MaxWeight],
\*                     edgeFaults' = edgeFaults - 1. Edge faults only
\*                     WORSEN; a "heal" back down is not modelled (the
\*                     CORE restore demo is implementation behaviour).
\* Fairness: WF on Flood(n) for every n — fault actions NEVER get
\* fairness (the adversary is bounded, not fair).
\* Claim once Init/Next exist: the budget makes "faults stop" automatic,
\* so the conditional property collapses to
\*   Property == <>[] PostCondition
\* Notes: there is no "finished" state — a periodic system is silent
\* between rounds; no sequence numbers — every round recomputes from
\* scratch, so stale state cannot survive a round.
====
