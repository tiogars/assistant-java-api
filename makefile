help:
	@echo "Available targets:"
	@echo "  help       Show this help message"
	@echo "  build      Build the project"
	@echo "  run        Run the project"
	@echo "  test       Run tests"
	@echo "  checkstyle Run checkstyle"
	@echo "  clean      Clean the project"
	@echo "  site       Generate project site"

test:
	mvn -f pom.xml test

checkstyle:
	mvn -f pom.xml checkstyle:check

build:
	mvn -f pom.xml package

clean:
	mvn -f pom.xml clean

site:
	mvn -f pom.xml site

pmd:
	mvn -f pom.xml pmd:check