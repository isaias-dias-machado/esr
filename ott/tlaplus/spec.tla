---- MODULE spec ----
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

Estrutura dos ficheiros TLA+:
  - spec.tla (este módulo): a especificação genérica, parametrizada por
    CONSTANTES — não contém nenhuma instância concreta.
  - MC_3nodes.tla, MC_4nodes.tla: instâncias para o TLC (uma por módulo).
    Cada <modulo>.cfg liga as CONSTANTES às definições da instância com
    "<-" (o parser do .cfg não aceita records como valores) e verifica
    tudo: invariantes de safety + a propriedade de convergência.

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
    configurado). Para o TLC as falhas são limitadas por orçamentos
    separados: MaxNodeFaults limita as MORTES de nós (variável
    nodeFaults) e MaxEdgeFaults as falhas de aresta (variável
    edgeFaults); regressos e restaurações são gratuitos, mas ficam
    limitados pelo número de mortes/falhas que os tornaram possíveis.
  - O oráculo (BestPaths/MinDist) avalia contra os valores ATUAIS de alive
    e weights: o oráculo partilha o modelo de falhas, senão nenhuma rota
    real conseguida satisfazê-lo.
  - Propriedade alvo: Property == <>[] PostCondition — os orçamentos
    tornam "as falhas param" automático, logo a convergência é
    incondicional.
  - NodeIDs/BlackNodes/Edges são CONSTANTES declaradas; cada .cfg as liga
    às definições da instância com "<-" (ver acima).
  - MinDist devolve Infinity quando não há caminho (nó inalcançável) —
    é isso que acontece quando um nó preto morre.

Implementação no ott (refinamentos documentados — o spec fica como está):
  - Mensagens: o spec não tem canal nem ações de envio — LearnPath(n)
    lê o valor ATUAL de paths[m]; no código, o anunciar/entregar/
    recomputar colapsa neste passo atómico. Não é um pressuposto de
    fiabilidade: o anúncio é state-transfer (o caminho completo,
    idempotente, repetido a cada período) — uma perda ou uma desordem
    só atrasa o aprendizado uma ronda, nunca o corrompe. O canal de
    controlo é TCP (fiável e ordenado) mas o algoritmo não depende
    disso; a assincronia relevante já está modelada: os LearnPath de
    todos os nós intercalam-se arbitrariamente.
  - Detetor de falhas: `alive` aqui é global e instantâneo; no código é
    LOCAL e limitado no tempo. HELLO (redial) = JoinNode de volta FRESH;
    GOODBYE (saída graciosa) = deteção imediata, mais forte que o
    KillNode silencioso do spec; silêncio além de um timeout de
    KEEPALIVEs = KillNode detetado. Um nó só conhece a vida dos vizinhos
    DIRETOS: o interior de um caminho oferecido é confiado ao anúncio do
    vizinho, e a staleness corrige-se por cascata (uma ronda de flood
    por salto). A convergência vira: timeout de deteção + O(diâmetro)
    rondas de flood.
  - Pesos: weights é o output de um serviço de latência — RTT por
    sonda/eco (ping): cada mensagem periódica leva o timestamp
    (nanoTime) do remetente e o receptor responde de imediato com o
    eco; o RTT usa apenas o relógio de quem mede (resolução de µs, sem
    truncar para ms). O código refina WeightRange com resolução total:
    EWMA sobre o RTT, custo da aresta = estimativa one-way (RTT/2) em µs,
    mínimo 1 — monótono estrito, sem buckets nem histerese, para no CORE
    (atrasos exatos em µs) qualquer diferença de latência mudar o custo
    e a melhor rota ser inequívoca. EdgeFault/HealEdge nunca são ações do
    código: são o ambiente — no CORE, subir a latência troca a rota,
    baixá-la restaura.
  - Por fluxo: o spec guarda um caminho por nó (anycast ao streamer mais
    próximo); o código replica o flood por servidor de origem (anúncio
    marcado com o servidor): paths[n][servidor], e Destinations do
    FlowEntry = filhos reverse-path (vizinhos cujo anúncio me tem como
    s[2]). Cada cópia é este algoritmo com os mesmos inputs — a prova
    transfere-se por composição; não se re-modela.
  - Os orçamentos (nodeFaults/edgeFaults) são artefactos do TLC: nunca
    existem no código. A topologia (Edges) é constante: criar/remover
    ligações está fora do modelo.
*)
\* ---------------- Static graph (constants: never change during a run) ----
CONSTANTS
    \* Ids of all nodes; ids of the black (streamer) nodes; the weighted
    \* edges (shape: EdgeType below). Bound by each MC_<instance>.cfg to
    \* that instance's definitions.
    NodeIDs,
         BlackNodes,
         Edges,
    \* Fault budgets (verification bounds, not system state): node
    \* DEATHS spend nodeFaults, edge faults (weight jumps to MaxWeight)
    \* spend edgeFaults. Returns (JoinNode) and heals (HealEdge) are
    \* free — each is bounded by the budgeted fault that enabled it.
         MaxNodeFaults,
         MaxEdgeFaults

WeightRange == { 1, 2, 3 }

\* The heaviest weight an edge can carry — where EdgeFault pushes it.
MaxWeight == CHOOSE w \in WeightRange: \A x \in WeightRange: w >= x

\* Number of nodes — the most a simple path can visit.
MaxLen == Cardinality(NodeIDs)

EdgeType == [from:NodeIDs, to:NodeIDs, w:WeightRange ]

\* The constants must be well-formed for the definitions below to make
\* sense. No duplicate undirected edges: ConfiguredWeight CHOOSEes among
\* the records of a pair, so a second record for the same pair would be
\* silently ignored.
ASSUME /\ BlackNodes \subseteq NodeIDs
       /\ \A e \in Edges: /\ { e.from, e.to } \subseteq NodeIDs
                          /\ e.from # e.to
                          /\ e.w \in WeightRange
       /\ \A e, f \in Edges: { e.from, e.to } = { f.from, f.to } => e = f
       /\ MaxNodeFaults \in Nat /\ MaxEdgeFaults \in Nat

Color(n) == IF n \in BlackNodes THEN "black" ELSE "grey"

IsEdge(a, b) == \E e \in Edges: { a, b } = { e.from, e.to }

\* Undirected edges as 2-element sets — the domain of the weights variable.
EdgeSet == { { e.from, e.to } : e \in Edges }


\* ---------------- Mutable state (variables) -------------------------------
\* paths[n]   : the path node n currently believes best; <<>> = "no route".
\* alive[n]   : FALSE is the "white"/dead node (cannot forward or receive).
\* weights[e] : CURRENT weight of undirected edge e \in EdgeSet.
\* nodeFaults : remaining death budget (KillNode; JoinNode is free). A
\*              MODELING ARTIFACT for TLC, not system state.
\* edgeFaults : remaining edge-fault budget (weight -> MaxWeight). A
\*              MODELING ARTIFACT for TLC, not system state.
\* They bound the adversary: budgeted faults stop once spent, and the
\* free actions (join/heal) are bounded by the budgeted fault that
\* enabled them — so the convergence claim needs no "faults eventually
\* stop" antecedent.
\* NOTE: there is no `dist` variable — a node's believed distance is
\* derivable from its stored path (PathW), so storing both would only
\* add a consistency obligation.
VARIABLES paths, alive, weights, nodeFaults, edgeFaults

\* Sentinel meaning "no path exists". Derived so it always exceeds every
\* real path weight: a simple path has at most MaxLen - 1 edges, each of
\* weight at most MaxWeight — no real path can reach the sentinel.
Infinity == MaxWeight * MaxLen + 1


\* ------------- Shortest-path definitions (the "oracle") -------------------
\* These read the CURRENT alive and weights — the oracle shares the fault
\* model of the algorithm, so it stays meaningful after KillNode/EdgeFault.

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
\* next LearnPath), and LearnPath must never copy such garbage.
Candidates(n) ==
  { s \in { <<n>> \o paths[m] : m \in Neighbours(n) } :
      /\ IsPath(s)
      /\ UsablePath(s)
      /\ s[Len(s)] \in BlackNodes }

\* The learning step for grey node n: among the valid candidates take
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

\* One periodic learning step of node n — the collapse of the code's
\* advertise/deliver/recompute. Black nodes are the anchors (distance
\* 0: the path is themselves); grey nodes REPLACE their belief with
\* BestCandidate(n) — never min(old, new): improvement-only is what
\* makes count-to-infinity possible.
LearnPath(n) ==
  /\ alive[n]
  /\ paths' = [paths EXCEPT ![n] = IF Color(n) = "black" THEN <<n>> ELSE BestCandidate(n)]
  /\ UNCHANGED << alive, weights, nodeFaults, edgeFaults >>

\* ---- faults (budgeted: KillNode, EdgeFault; free-but-bounded:
\* ---- JoinNode, HealEdge; never fair) ----

\* Node death: the node stops acting; its own entry is cleared (tidy —
\* it also keeps ValidPaths trivially true for the dead node).
KillNode(n) ==
  /\ alive[n] /\ nodeFaults > 0
  /\ alive' = [alive EXCEPT ![n] = FALSE]
  /\ paths' = [paths EXCEPT ![n] = << >>]
  /\ nodeFaults' = nodeFaults - 1
  /\ UNCHANGED << weights, edgeFaults >>

\* Node return/join: a crashed process loses memory, so it comes back
\* FRESH (empty entry) and learns from the next flood rounds. Immediate —
\* any k-round delay is implementation narrative, not correctness.
\* FREE (no budget), like HealEdge: only a killed node can be dead, and
\* kills are budgeted, so joins are bounded by kills and the disturbance
\* still provably stops.
JoinNode(n) ==
  /\ ~alive[n]
  /\ alive' = [alive EXCEPT ![n] = TRUE]
  /\ paths' = [paths EXCEPT ![n] = << >>]
  /\ UNCHANGED << weights, nodeFaults, edgeFaults >>

\* Edge fault: the weight jumps to the worst possible (congestion /
\* added latency). Only worsens.
EdgeFault(e) ==
  /\ edgeFaults > 0 /\ weights[e] # MaxWeight
  /\ weights' = [weights EXCEPT ![e] = MaxWeight]
  /\ edgeFaults' = edgeFaults - 1
  /\ UNCHANGED << alive, paths, nodeFaults >>

\* Restoration: the edge goes back to its configured weight. FREE (no
\* budget): it is only enabled on a perturbed edge, and re-perturbing
\* costs budget — so the total number of heals is bounded by the number
\* of edge faults, and faults still provably stop.
HealEdge(e) ==
  /\ weights[e] # ConfiguredWeight(e)
  /\ weights' = [weights EXCEPT ![e] = ConfiguredWeight(e)]
  /\ UNCHANGED << alive, paths, nodeFaults, edgeFaults >>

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
  \/ \E n \in NodeIDs : LearnPath(n) \/ KillNode(n) \/ JoinNode(n)
  \/ \E e \in EdgeSet : EdgeFault(e) \/ HealEdge(e)

vars == << paths, alive, weights, nodeFaults, edgeFaults >>

\* Fairness: every alive node runs its learning step infinitely often
\* (the periodic flood); faults are the adversary — bounded, never
\* fair.
Fairness == \A n \in NodeIDs : WF_vars(LearnPath(n))

Spec == Init /\ [][Next]_vars /\ Fairness

\* Always-hold structural safety: every stored path is a simple path
\* from its own node ending at a black node. (A fault can leave dead
\* nodes ON a path — ValidPaths does not care; the next LearnPath drops
\* them.)
ValidPaths ==
  \A n \in NodeIDs :
    \/ paths[n] = << >>
    \/ /\ IsPath(paths[n])
       /\ paths[n][1] = n
       /\ paths[n][Len(paths[n])] \in BlackNodes

\* The goal claim: faults are bounded (budgets), learning steps are
\* fair, so eventually — and forever after — every alive node holds a
\* correct route (or correctly reports none).
Property == <>[] PostCondition

====
