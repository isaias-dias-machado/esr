---- MODULE abstract ----
EXTENDS TLC, Naturals, FiniteSets, Sequences

(*
Num grafo não direcionado existem dois tipos de nós: preto e cinzento.
Os pesos das arestas são conhecidos.
O objetivo do algoritmo é que cada nó consiga determinar o caminho mais curto até um nó preto.

Este módulo tem duas camadas:
  1. A camada matemática (constantes + definições): descreve o grafo e o que
     significa "caminho mais curto até um nó preto" (o oráculo BestPaths).
  2. O contrato (variáveis + invariantes): o que o algoritmo tem de garantir.

O algoritmo em si (Init/Next) será escrito por cima disto — ver TODO no fim.
*)

\* ---------------- Static graph (constants: never change during a run) ----

NodeIDs == { 1, 2, 3, 4, 5, 6 }
BlackNodes == { 1, 6 }
WeightRange == { 1, 2, 3 }

\* One node is a RECORD (not a set): node.id and node.color exist.
NodeType == [ id: NodeIDs, color: { "black", "grey" } ]

Nodes ==
  { [ id |-> 1, color |-> "black" ],
    [ id |-> 2, color |-> "grey" ],
    [ id |-> 3, color |-> "grey" ],
    [ id |-> 4, color |-> "grey" ],
    [ id |-> 5, color |-> "grey" ],
    [ id |-> 6, color |-> "black" ] }

\* Sanity check on the constants: the black ids match the black nodes.
ColorsAgreeWithBlackNodes == \A n \in Nodes : (n.color = "black") <=> (n.id \in BlackNodes)

EdgeType == [ from: NodeIDs, to: NodeIDs, w: WeightRange ]

Edges ==
  { [ from |-> 1, to |-> 2, w |-> 1 ],
    [ from |-> 2, to |-> 3, w |-> 1 ],
    [ from |-> 2, to |-> 4, w |-> 1 ],
    [ from |-> 3, to |-> 4, w |-> 1 ],
    [ from |-> 3, to |-> 5, w |-> 1 ],
    [ from |-> 4, to |-> 5, w |-> 1 ],
    [ from |-> 5, to |-> 6, w |-> 1 ] }

\* TRUE iff some edge connects a and b (edges are treated as undirected).
IsEdge(a, b) == \E e \in Edges : { a, b } = { e.from, e.to }

\* Weight of the (unique) edge between a and b.
\* Only call it when IsEdge(a, b): otherwise CHOOSE has no candidate and this
\* has no value.
EdgeW(a, b) == LET e == CHOOSE e \in Edges : { a, b } = { e.from, e.to } IN e.w

\* ------------- Shortest-path definitions (the "oracle") -------------------

MaxLen == Cardinality(NodeIDs)

\* All non-empty sequences of node ids (each sequence of length k is a
\* function with domain 1..k).
Seqs == UNION { [ 1 .. k -> NodeIDs ] : k \in 1 .. MaxLen }

\* s is a simple path: no repeated node, consecutive nodes are neighbours.
IsPath(s) ==
  /\ \A i, j \in 1 .. Len(s) : i < j => s[i] # s[j]
  /\ \A i \in 1 .. Len(s) - 1 : IsEdge(s[i], s[i + 1])

\* Total weight of path s (a single node weighs 0).
RECURSIVE PathW(_)
PathW(s) == IF Len(s) <= 1 THEN 0 ELSE EdgeW(s[1], s[2]) + PathW(Tail(s))

\* All simple paths from v to any black node.
\* A black node v is included via the single-node path <<v>> of weight 0.
PathsToBlack(v) == { s \in Seqs : /\ IsPath(s)
                                /\ s[1] = v
                                /\ s[Len(s)] \in BlackNodes }

\* Minimum weight over all paths from v to a black node.
\* (Only meaningful while PathsToBlack(v) is non-empty; CHOOSE over an empty
\* set has no value.)
MinDist(v) ==
  LET W == { PathW(s) : s \in PathsToBlack(v) }
  IN CHOOSE w \in W : \A x \in W : w <= x

\* The set of shortest paths from v to a black node.
BestPaths(v) == { s \in PathsToBlack(v) : PathW(s) = MinDist(v) }

\* ---------------- Mutable state (variables) -------------------------------

\* paths[n]     : the path node n currently believes is its best path to a
\*               black node; <<>> means "nothing yet".
\* nodeState[n] : "waiting" while n is still searching, "finished" once n has
\*                locked its answer in.
VARIABLES paths, nodeState

NodeStates == { "waiting", "finished" }
PathValues == Seqs \union { << >> }

TypeOK ==
  /\ paths \in [ NodeIDs -> PathValues ]
  /\ nodeState \in [ NodeIDs -> NodeStates ]

\* ---------------- The contract (invariants) -------------------------------

\* Every finished node has a genuinely shortest path.
\* This must hold in EVERY state of every behaviour, not only at the end:
\* a node may never lock in a wrong answer, not even temporarily.
Correct == \A n \in NodeIDs : paths[n] \in BestPaths(n)

\* The algorithm has ended: nobody is still searching.
Terminated == \A n \in NodeIDs : nodeState[n] = "finished"

\* Safety contract: types are respected AND once everything is finished the
\* answer is correct. (Terminated => Correct cannot be "finished" demanded
\* unconditionally: an invariant must also hold in the initial state.)
Invariant ==
  /\ TypeOK
  /\ (Terminated => Correct)

\* TODO (algorithm workstream): define Init and Next, e.g.
\*   Init: black nodes start paths[n] = <<n>>, nodeState[n] = "finished";
\*         grey nodes start paths[n] = <<>>, nodeState[n] = "waiting".
\*   Next: a grey node n with a neighbour m such that
\*         dist[m] + EdgeW(n, m) < dist[n]  adopts  <<n>> \o paths[m].
\*   (this needs a dist variable, added when writing the algorithm)

====
