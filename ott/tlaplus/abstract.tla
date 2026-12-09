---- MODULE abstract ----
EXTENDS TLC, Naturals, FiniteSets, Sequences


(*
Num grafo não direcionado existem dois tipos de nós: preto e cinzento.
Os pesos das arestas são conhecidos.
O objetivo do algoritmo é que cada nó consiga determinar o caminho mais curto até um nó preto.
*)
NodeIDs == { 1, 2, 3, 4, 5, 6 }
BlackNodes == { 1, 6 }

WeightRange == { 1, 2, 3 }

NodeType == [id:NodeIDs, color:{ "black", "grey" } ]
Nodes ==
  { { 1, "black" },
    { 2, "grey" },
    { 3, "grey" },
    { 4, "grey" },
    { 5, "grey" },
    { 6, "black" }
  }

EdgeType == [from:NodeIDs, to:NodeIDs, w:WeightRange ]
Edges ==
  { [ from |-> 1, to |-> 2, w |-> 1 ],
    [ from |-> 2, to |-> 3, w |-> 1 ],
    [ from |-> 2, to |-> 4, w |-> 1 ],
    [ from |-> 3, to |-> 4, w |-> 1 ],
    [ from |-> 3, to |-> 5, w |-> 1 ],
    [ from |-> 4, to |-> 5, w |-> 1 ],
    [ from |-> 5, to |-> 6, w |-> 1 ]
  }

IsEdge(a, b) == \E e \in Edges: { a, b } = { e.from, e.to }

EdgeW(a, b) == LET e == CHOOSE e \in Edges: { a, b } = { e.from, e.to } IN e.w

VARIABLE paths

MaxLen == Cardinality(NodeIDs)
Seqs == UNION {[1 .. k -> NodeIDs]: k \in 1 .. MaxLen}

IsPath(s) ==
  /\ \A i, j \in 1 .. Len(s): i < j => s[i] # s[j]
  /\ \A i \in 1 .. Len(s) - 1: IsEdge(s[i], s[i + 1])

RECURSIVE PathW(_)
PathW(s) == IF Len(s) <= 1 THEN 0 ELSE EdgeW(s[1], s[2]) + PathW(Tail(s))

PathsToBlack(v) == {s \in Seqs: /\ IsPath(s)
                                /\ s[1] = v
                                /\ s[Len(s)] \in BlackNodes}

MinDist(v) ==
  LET W == {PathW(s): s \in PathsToBlack(v)}
  IN CHOOSE w \in W: \A x \in W: w <= x

BestPaths(v) == {s \in PathsToBlack(v): PathW(s) = MinDist(v)}

VARIABLE paths, 

MessagesType == [from]
TypeOK == paths \in [NodeIDs -> Seqs]

Invariant ==
  /\ TypeOK
  /\ \A node \in Nodes:
    /\ node.state = "finished"
    /\ paths[node.id] \in BestPaths(n)

Flood(node) ==
    /\ node.color = "black"
    /\ node.state = "waiting"
    /\ \A neighbor \in Neighbors(node.id) :


====