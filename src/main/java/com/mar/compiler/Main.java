package com.mar.compiler;

import java.io.BufferedInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.old_parser.Parser;

public class Main {
	
	public static void main(String[] args) throws Exception {
		var src = getSrc(args);
		var lexer = new Lexer(src);
		var tokens = lexer.getTokens();
		
		var parser = new Parser(tokens);
		var unit = parser.parseCompilationUnit();
		
		unit.declarations().forEach(IO::println);
	}
	
	private static String getSrc(String[] args) throws Exception {
		if (args.length > 0) {
			return Files.readString(Path.of(args[0]), StandardCharsets.UTF_8);
		} else {
			try (var buf = new BufferedInputStream(Main.class.getResourceAsStream("example.mar"))) {
				byte[] data = buf.readAllBytes();
				return new String(data, StandardCharsets.UTF_8);
			}
		}
	}
	
}

