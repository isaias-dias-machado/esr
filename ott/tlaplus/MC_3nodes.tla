---- MODULE MC_3nodes ----
\* Model-checking instance: the 3-node line, streamer 3.
\* The smallest full-check instance: tiny state space (~100 states), so
\* MC_3nodes.cfg checks EVERYTHING — safety invariants and the
\* convergence property. This is the fast iteration loop.
EXTENDS spec

NodeIDs3 == { 1, 2, 3 }
BlackNodes3 == { 3 }
Edges3 ==
  { [ from |-> 1, to |-> 2, w |-> 1 ],
    [ from |-> 2, to |-> 3, w |-> 1 ] }

====
