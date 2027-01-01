package com.mar.compiler.ast;

import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.type.*;

public interface ASTVisitor<R, C> {
    R visitSimpleType(SimpleType simpleType, C context);
    default R visitMemberType(MemberType memberType, C context) {
        throw new UnsupportedOperationException("visitMemberType is not implemented in " + getClass().getSimpleName());
    }
    default R visitQualifiedType(QualifiedType qualifiedType, C context) {
        throw new UnsupportedOperationException("visitQualifiedType is not implemented in " + getClass().getSimpleName());
    }
    default R visitOptionalType(OptionalType optionalType, C context) {
        throw new UnsupportedOperationException("visitOptionalType is not implemented in " + getClass().getSimpleName());
    }
    R visitParameterizedType(ParameterizedType parameterizedType, C context);
    R visitPointerType(PointerType pointerType, C context);
    R visitArrayType(ArrayType arrayType, C context);
    R visitFunctionType(FunctionType functionType, C context);
    R visitManagedReferenceType(ManagedReferenceType managedReferenceType, C context);
    default R visitWildcardType(WildcardType wildcardType, C context) {
        throw new UnsupportedOperationException("visitWildcardType is not implemented in " + getClass().getSimpleName());
    }

    R visitLiteralExpression(LiteralExpression expression, C context);
    default R visitStringInterpolationExpression(StringInterpolationExpression stringInterpolationExpression, C context) {
        throw new UnsupportedOperationException("visitStringInterpolationExpression is not implemented in " + getClass().getSimpleName());
    }
    R visitUnaryExpression(UnaryExpression expression, C context);
    R visitBinaryExpression(BinaryExpression binaryExpression, C context);
    R visitIdentifierExpression(IdentifierExpression identifierExpression, C context);
    R visitMemberAccessExpression(MemberAccessExpression memberAccessExpression, C context);
    R visitCallExpression(CallExpression callExpression, C context);
    R visitTernaryExpression(TernaryExpression ternaryExpression, C context);
    R visitAssignmentExpression(AssignmentExpression assignmentExpression, C context);
    R visitIndexExpression(IndexExpression indexExpression, C context);
    R visitNullAssertionExpression(NullAssertionExpression nullAssertionExpression, C context);
    R visitPipelineExpression(PipelineExpression pipelineExpression, C context);
    R visitAsmExpression(AsmExpression asmExpression, C context);
    R visitSwapExpression(SwapExpression swapExpression, C context);
    default R visitAwaitExpression(AwaitExpression awaitExpression, C context) {
        throw new UnsupportedOperationException("visitAwaitExpression is not implemented in " + getClass().getSimpleName());
    }
    default R visitAsyncBlockExpression(AsyncBlockExpression asyncBlockExpression, C context) {
        throw new UnsupportedOperationException("visitAsyncBlockExpression is not implemented in " + getClass().getSimpleName());
    }
    default R visitLambdaExpression(LambdaExpression lambdaExpression, C context) {
        throw new UnsupportedOperationException("visitLambdaExpression is not implemented in " + getClass().getSimpleName());
    }
    R visitDummyExpression(DummyExpression dummyExpression, C context);
    default R visitInitializerExpression(InitializerExpression initializerExpression, C context) {
        throw new UnsupportedOperationException("visitInitializerExpression is not implemented in " + getClass().getSimpleName());
    }
    default R visitDummyLiteralExpression(DummyLiteralExpression dummyLiteralExpression, C context) {
        throw new UnsupportedOperationException("visitDummyLiteralExpression is not implemented in " + getClass().getSimpleName());
    }
    R visitBlockExpression(BlockExpression blockExpression, C context);
    default R visitSafetyBlockExpression(SafetyBlockExpression safetyBlockExpression, C context) {
        throw new UnsupportedOperationException("visitSafetyBlockExpression is not implemented in " + getClass().getSimpleName());
    }
    R visitNewObjectExpression(NewObjectExpression newObjectExpression, C context);
    default R visitNewBraceExpression(NewBraceExpression newBraceExpression, C context) {
        throw new UnsupportedOperationException("visitNewBraceExpression is not implemented in " + getClass().getSimpleName());
    }
    default R visitNewValueExpression(NewValueExpression newValueExpression, C context) {
        throw new UnsupportedOperationException("visitNewValueExpression is not implemented in " + getClass().getSimpleName());
    }
    R visitNewArrayExpression(NewArrayExpression newArrayExpression, C context);
    R visitStackArrayAllocationExpression(StackArrayAllocationExpression stackArrayAllocationExpression, C context);
    R visitSliceExpression(SliceExpression sliceExpression, C context);
    R visitCastExpression(CastExpression castExpression, C context);
    R visitSizeofExpression(SizeofExpression sizeofExpression, C context);
    default R visitTypeOfExpression(TypeOfExpression typeOfExpression, C context) {
        throw new UnsupportedOperationException("visitTypeOfExpression is not implemented in " + getClass().getSimpleName());
    }
    R visitThisExpression(ThisExpression thisExpression, C context);
    R visitSuperExpression(SuperExpression superExpression, C context);
    R visitTypeCheckExpression(TypeCheckExpression typeCheckExpression, C context);
    R visitAsBindingExpression(AsBindingExpression asBindingExpression, C context);
    R visitHasCheckExpression(HasCheckExpression hasCheckExpression, C context);

    R visitExpressionStatement(ExpressionStatement expressionStatement, C context);
    R visitBlockStatement(BlockStatement blockStatement, C context);
    default R visitSynchronizedStatement(SynchronizedStatement synchronizedStatement, C context) {
        throw new UnsupportedOperationException("visitSynchronizedStatement is not implemented in " + getClass().getSimpleName());
    }
    default R visitDeferStatement(DeferStatement deferStatement, C context) {
        throw new UnsupportedOperationException("visitDeferStatement is not implemented in " + getClass().getSimpleName());
    }
    default R visitSafetyBlockStatement(SafetyBlockStatement safetyBlockStatement, C context) {
        throw new UnsupportedOperationException("visitSafetyBlockStatement is not implemented in " + getClass().getSimpleName());
    }
    R visitVariableDeclarationStatement(VariableDeclarationStatement variableDeclarationStatement, C context);
    R visitIfStatement(IfStatement ifStatement, C context);
    R visitWhileStatement(WhileStatement whileStatement, C context);
    R visitDoWhileStatement(DoWhileStatement doWhileStatement, C context);
    R visitForStatement(ForStatement forStatement, C context);
    default R visitForEachStatement(ForEachStatement forEachStatement, C context) {
        throw new UnsupportedOperationException("visitForEachStatement is not implemented in " + getClass().getSimpleName());
    }
    R visitBreakStatement(BreakStatement breakStatement, C context);
    R visitContinueStatement(ContinueStatement continueStatement, C context);
    R visitYieldStatement(YieldStatement yieldStatement, C context);
    R visitLabeledStatement(LabeledStatement labeledStatement, C context);
    R visitSwitchStatement(SwitchStatement switchStatement, C context);
    R visitReturnStatement(ReturnStatement returnStatement, C context);
    default R visitThrowStatement(ThrowStatement throwStatement, C context) {
        throw new UnsupportedOperationException("visitThrowStatement is not implemented in " + getClass().getSimpleName());
    }
    default R visitTryStatement(TryStatement tryStatement, C context) {
        throw new UnsupportedOperationException("visitTryStatement is not implemented in " + getClass().getSimpleName());
    }
    R visitFunctionDeclarationStatement(FunctionDeclarationStatement functionDeclarationStatement, C context);
    R visitStructDeclarationStatement(StructDeclarationStatement structDeclarationStatement, C context);
    R visitUnionDeclarationStatement(UnionDeclarationStatement unionDeclarationStatement, C context);
    R visitClassDeclarationStatement(ClassDeclarationStatement classDeclarationStatement, C context);
    R visitInterfaceDeclarationStatement(InterfaceDeclarationStatement interfaceDeclarationStatement, C context);
    R visitAnnotationDeclarationStatement(AnnotationDeclarationStatement annotationDeclarationStatement, C context);
    R visitEnumDeclarationStatement(EnumDeclarationStatement enumDeclarationStatement, C context);
    default R visitDummyDeclarationStatement(DummyDeclarationStatement dummyDeclarationStatement, C context) {
        throw new UnsupportedOperationException("visitDummyDeclarationStatement is not implemented in " + getClass().getSimpleName());
    }
    R visitConstructorDeclarationStatement(ConstructorDeclarationStatement constructorDeclarationStatement, C context);
    R visitPropertyDeclarationStatement(PropertyDeclarationStatement propertyDeclarationStatement, C context);
    R visitImportDeclarationStatement(ImportDeclarationStatement importDeclarationStatement, C context);

}