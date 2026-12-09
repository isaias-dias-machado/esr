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

Forward-compatibility para os refinamentos futuros (self-stabilization):
  - NodeIDs, BlackNodes e Edges são CONSTANTES declaradas e o ficheiro .cfg
    liga-as a definições com "<-" (o parser do .cfg não aceita records
    como valores). Para outra instância, basta um .cfg que ligue as
    constantes a outras definições.
  - MinDist devolve Infinity quando não há caminho (nó inalcançável) —
    prepara a cor "branca" (nós mortos) do refinamento.
  - Pesos dinâmicos e nós mortos serão VARIÁVEIS dos módulos de refinamento;
    esta camada matemática será reutilizada por eles.
*)

\* ---------------- Static graph (constants: never change during a run) ----

CONSTANTS
    \* Ids of all nodes; ids of the black (streamer) nodes; the weighted
    \* edges (shape: EdgeType below). The .cfg binds them to one of the
    \* instance definitions (NodeIDs6 / Edges6 here, or a smaller one).
    NodeIDs,
    BlackNodes,
    Edges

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
    [ from |-> 5, to |-> 6, w |-> 1 ] }

WeightRange == { 1, 2, 3 }

\* Shape of one edge record, for documentation of the Edges constant.
EdgeType == [ from: NodeIDs, to: NodeIDs, w: WeightRange ]

\* The constants must be well-formed for the definitions below to make sense.
ASSUME /\ BlackNodes \subseteq NodeIDs
       /\ \A e \in Edges : /\ { e.from, e.to } \subseteq NodeIDs
                           /\ e.from # e.to
                           /\ e.w \in WeightRange

\* Role of a node, derived from the constants: black = streamer, grey = relay.
\* (Identity is static; being alive/dead will be a variable in refinements.)
Color(n) == IF n \in BlackNodes THEN "black" ELSE "grey"

\* TRUE iff some edge connects a and b (edges are treated as undirected).
IsEdge(a, b) == \E e \in Edges : { a, b } = { e.from, e.to }

\* Weight of the (unique) edge between a and b.
\* Only call it when IsEdge(a, b): otherwise CHOOSE has no candidate and this
\* has no value.
EdgeW(a, b) == LET e == CHOOSE e \in Edges : { a, b } = { e.from, e.to } IN e.w

\* Sentinel meaning "no path exists". Must exceed every real path weight:
\* a simple path has at most MaxLen - 1 edges of weight at most 3, and
\* 1000 is comfortably above that.
Infinity == 1000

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

\* Minimum weight over all paths from v to a black node,
\* or Infinity when v cannot reach any black node (e.g. a dead streamer
\* in the refinement).
MinDist(v) ==
  IF PathsToBlack(v) = {}
    THEN Infinity
    ELSE LET W == { PathW(s) : s \in PathsToBlack(v) }
         IN CHOOSE w \in W : \A x \in W : w <= x

\* The set of shortest paths from v to a black node; empty when v is
\* unreachable from every black node.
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
\* (In this static instance every node can reach a black node; refinements
\* with dead nodes must quantify over alive nodes only.)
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
