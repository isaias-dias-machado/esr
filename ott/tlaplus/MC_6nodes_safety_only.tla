---- MODULE MC_6nodes_safety_only ----
\* Model-checking instance: the 6-node scenario, two streamers (1, 6).
\* SAFETY ONLY: the convergence property on 6 nodes is too slow for TLC
\* iteration (the liveness tableau dominates); the safety state space is
\* still cheap (few thousand states, ~3 s), so MC_6nodes_safety_only.cfg
\* checks the invariants only.
EXTENDS spec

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

====
