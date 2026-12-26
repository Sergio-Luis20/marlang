package com.mar.compiler;

public record Position(int row, int col, int endRow, int endCol) {

    public Position(int row, int col) {
        this(row, col, row, col);
    }

    public boolean hasSpan() {
        return endRow > row || (endRow == row && endCol > col);
    }

    public Position to(Position end) {
        if (end == null || (end.row <= 0 && end.endRow <= 0)) {
            return this;
        }
        if (this.row <= 0 && this.endRow <= 0) {
            return end;
        }
        int sRow = this.row;
        int sCol = this.col;
        int eRow = end.hasSpan() ? end.endRow : end.row;
        int eCol = end.hasSpan() ? end.endCol : end.col;
        if (eRow < sRow || (eRow == sRow && eCol < sCol)) {
            return this;
        }
        return new Position(sRow, sCol, eRow, eCol);
    }

    public static Position span(Position start, Position end) {
        if (start == null) {
            return end;
        }
        return start.to(end);
    }

    public boolean contains(int r, int c) {
        if (row <= 0 || r < row) {
            return false;
        }
        if (!hasSpan()) {
            return r == row && c == col;
        }
        if (r > endRow) {
            return false;
        }
        if (r == row && c < col) {
            return false;
        }
        if (r == endRow && c >= endCol) {
            return false;
        }
        return true;
    }
}
