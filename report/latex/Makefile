MAIN := ESR-TP2-PL3-G6-Rel

.PHONY: all pages watch clean

all: $(MAIN).pdf

$(MAIN).pdf: $(MAIN).tex references.bib llncs.cls
	latexmk -pdf -interaction=nonstopmode $(MAIN).tex

# mostra o número de páginas do PDF (limite do enunciado: 12)
pages: $(MAIN).pdf
	@pdfinfo $(MAIN).pdf | grep '^Pages'

watch:
	latexmk -pvc -pdf $(MAIN).tex

clean:
	latexmk -C
