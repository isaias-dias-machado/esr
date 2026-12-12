# Relatório ESR TP2 — LaTeX (LNCS)

Diretório do relatório final do TP2 (grupo PL36 = PL3/G6) em formato de
artigo LNCS (`llncs.cls`, máximo 12 páginas), segundo o enunciado e a rubric
(`ott/context/rubric.md`).

## Ficheiros

| Ficheiro | Papel |
|---|---|
| `ESR-TP2-PL3-G6-Rel.tex` | documento principal; o PDF gerado tem o nome de submissão exigido (`ESR-TP2-PL3-G6-Rel.pdf`) |
| `llncs.cls` | classe LNCS (v2.26) incluída para o diretório ser autocontido |
| `references.bib` | bibliografia (citar com `\cite{...}`) |
| `Makefile` | `make` compila, `make pages` mostra o nº de páginas, `make watch` recompila ao gravar, `make clean` limpa |
| `figures/` | figuras (topologias, diagramas, gráficos) referenciadas com `\includegraphics` |

## Compilar

```sh
cd report/latex
make          # gera ESR-TP2-PL3-G6-Rel.pdf
make pages    # confirma o limite de 12 páginas
```

Requer `latexmk` + `pdflatex` (TeX Live). A classe `llncs.cls` está incluída
neste diretório, pelo que a compilação não depende da instalação do sistema.

## Estrutura do artigo (recomendada pelo enunciado)

1. Introdução
2. Arquitetura da solução
3. Especificação do(s) protocolo(s) — formato das mensagens, interações
4. Implementação — detalhes, parâmetros, bibliotecas
5. Testes e resultados
6. Conclusões e trabalho futuro

As secções do `.tex` já seguem esta estrutura, com comentários `TODO` nos
pontos a desenvolver. O material de evidência (capturas, logs, medições,
figuras) está em `../evidence/`.

## Notas

- Texto em português, UTF-8 direto (o `babel-portuguese` não está instalado
  neste sistema; se instalado, basta adicionar `\usepackage[portuges]{babel}`).
- Submissão no Blackboard: `ESR-TP2-PL3-G6-Rel.pdf` + `ESR-TP2-PL3-G6-Codigo.zip`.
