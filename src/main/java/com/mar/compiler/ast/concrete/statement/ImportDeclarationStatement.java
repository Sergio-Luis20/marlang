package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;

import java.util.List;

/**
 * Import declaration statement supporting:
 * <ul>
 *   <li>{@link Kind#NORMAL}: standard {@code import a.b;}, {@code import a.*;}, {@code import a.b as c;};</li>
 *   <li>{@link Kind#PUBLIC}: transitive re-export {@code public import a.b;}, {@code public import a.*;},
 *       {@code public import a.b.Sym as Alias;};</li>
 *   <li>{@link Kind#CHILD}: multifile module part declaration {@code import child a.b;} / {@code import child a.*;};</li>
 *   <li>{@link Kind#PARENT}: multifile module parent handshake {@code import parent a.a;}.</li>
 * </ul>
 */
public record ImportDeclarationStatement(
        List<AnnotationUse> annotations,
        Token keyword,
        Kind kind,
        List<Token> pathSegments,
        boolean wildcard,
        Token alias
) implements Statement {

    public enum Kind {
        NORMAL,
        PUBLIC,
        CHILD,
        PARENT
    }

    public ImportDeclarationStatement {
        annotations = annotations == null ? List.of() : List.copyOf(annotations);
    }

    public ImportDeclarationStatement(Token keyword, Kind kind, List<Token> pathSegments, boolean wildcard, Token alias) {
        this(List.of(), keyword, kind, pathSegments, wildcard, alias);
    }

    public ImportDeclarationStatement(Token keyword, List<Token> pathSegments, boolean wildcard, Token alias) {
        this(List.of(), keyword, Kind.NORMAL, pathSegments, wildcard, alias);
    }

    public boolean isPublic() {
        return kind == Kind.PUBLIC;
    }

    public boolean isChild() {
        return kind == Kind.CHILD;
    }

    public boolean isParent() {
        return kind == Kind.PARENT;
    }

    public boolean isStructural() {
        return kind == Kind.CHILD || kind == Kind.PARENT;
    }

    @Override
    public Position pos() {
        return keyword.pos().to(alias != null ? alias.pos() : (!pathSegments.isEmpty() ? pathSegments.getLast().pos() : keyword.pos()));
    }

    public String qualifiedPath() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pathSegments.size(); i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(pathSegments.get(i).lexeme());
        }
        return sb.toString();
    }

    public String qualifierName() {
        if (alias != null) {
            return alias.lexeme();
        }
        return pathSegments.getLast().lexeme();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitImportDeclarationStatement(this, context);
    }
}
