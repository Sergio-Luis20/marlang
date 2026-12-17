package com.mar.compiler;

import com.mar.compiler.old_ast.*;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.lexer.LexicalException;
import com.mar.compiler.old_parser.*;
import com.mar.compiler.parser.SyntaxException;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public class CompilerDriver {
	
    private final Program program = new Program();
    private final Queue<String> compilationQueue = new LinkedList<>();
    private final Path srcRoot;

    public CompilerDriver(String srcRootPath) {
        this.srcRoot = Paths.get(srcRootPath).toAbsolutePath().normalize();
    }

    public Program compile(String entryPointRelativePath) throws IOException, SyntaxException, LexicalException {
        Path entryPointPath = srcRoot.resolve(entryPointRelativePath).toAbsolutePath().normalize();
        String mainKey = srcRoot.relativize(entryPointPath).toString().replace("\\", "/");

        compilationQueue.add(mainKey);

        while (!compilationQueue.isEmpty()) {
            String currentModuleKey = compilationQueue.poll(); // Ex: "meu/arquivo/Teste.mar"

            if (program.containsUnit(currentModuleKey)) {
                continue;
            }

            Path absolutePath = srcRoot.resolve(currentModuleKey);
            if (!Files.exists(absolutePath)) {
                throw new IOException("Source file not found: " + absolutePath);
            }

            String sourceCode = Files.readString(absolutePath);

            Lexer lexer = new Lexer(sourceCode);
            List<Token> tokens = lexer.getTokens();
            Parser parser = new Parser(tokens);

            CompilationUnit unit = parser.parseCompilationUnit();

            program.addUnit(currentModuleKey, unit);

            unit.declarations().stream()
                    .filter(stmt -> stmt instanceof ImportDeclarationStatement)
                    .map(stmt -> (ImportDeclarationStatement) stmt)
                    .map(stmt -> stmt.path() + ".mar")
                    .filter(importKey -> !program.containsUnit(importKey))
                    .forEach(compilationQueue::add);
        }

        validateMainExists(mainKey);

        return program;
    }

    private void validateMainExists(String mainKey) throws SyntaxException {
        CompilationUnit mainUnit = program.getUnit(mainKey);

        boolean hasMain = mainUnit.declarations().stream()
                .filter(stmt -> stmt instanceof FunctionDeclarationStatement)
                .map(stmt -> (FunctionDeclarationStatement) stmt)
                .anyMatch(func -> func.name().lexeme().equals("main"));

        if (!hasMain) {
            throw new SyntaxException("Linker Error: Entry point file '" + mainKey + "' must contain a 'void main()' function.");
        }
    }
    
}