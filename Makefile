JAVA_RUN = sh tools/java.sh
SOURCES := $(shell find src -name '*.java')
.PHONY: all test test-project2 benchmark clean
all: build/.compiled
build/.compiled: $(SOURCES) tools/java.sh Makefile
	mkdir -p build
	@if command -v javac >/dev/null 2>&1; then \
		javac -source 17 -target 17 -Xlint:-options -encoding UTF-8 -d build $(SOURCES); \
	else \
		$(JAVA_RUN) -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -Xlint:-options -encoding UTF-8 -d build $(SOURCES); \
	fi
	touch $@
test: all
	python3 -m unittest discover -s tests -v
test-project2: all
	python3 -m unittest discover -s tests -p 'test_project2.py' -v
benchmark: all
	python3 tools/project2_benchmark.py --output measurements
	python3 tools/correlation_experiment.py --output measurements
	python3 tools/generate_reports.py
clean:
	rm -rf build

.PHONY: jar
jar: all
	python3 tools/package_jar.py
