---- MODULE MC_4nodes ----
\* Model-checking instance: the 4-node square, streamer 4.
\*       1 ---- 2
\*       |      |
\*       3 ---- 4
\* Node 1 has TWO equal-cost routes (<<1,2,4>> and <<1,3,4>>): this is
\* the instance that exercises the pid tie-break inside the full check,
\* including rerouting after node 2 or 3 dies.
EXTENDS spec

NodeIDs4 == { 1, 2, 3, 4 }
BlackNodes4 == { 4 }
Edges4 ==
  { [ from |-> 1, to |-> 2, w |-> 1 ],
    [ from |-> 1, to |-> 3, w |-> 1 ],
    [ from |-> 2, to |-> 4, w |-> 1 ],
    [ from |-> 3, to |-> 4, w |-> 1 ] }

====
