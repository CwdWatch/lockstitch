package examples;

import java.util.ArrayList;
import java.util.List;

/** Switch-based state machine tokenizer plus a tiny expression evaluator. */
public final class Tokenizer {
    static final int START = 0, NUM = 1, IDENT = 2, OP = 3, STR = 4;

    static List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        int state = START, begin = 0;
        for (int i = 0; i <= s.length(); i++) {
            char c = i < s.length() ? s.charAt(i) : '\0';
            switch (state) {
                case START:
                    if (Character.isDigit(c)) { state = NUM; begin = i; }
                    else if (Character.isLetter(c) || c == '_') { state = IDENT; begin = i; }
                    else if (c == '"') { state = STR; begin = i; }
                    else if ("+-*/()=<>".indexOf(c) >= 0 && c != 0) { out.add(String.valueOf(c)); }
                    break;
                case NUM:
                    if (!Character.isDigit(c)) { out.add("N:" + s.substring(begin, i)); state = START; i--; }
                    break;
                case IDENT:
                    if (!(Character.isLetterOrDigit(c) || c == '_')) { out.add("I:" + s.substring(begin, i)); state = START; i--; }
                    break;
                case STR:
                    if (c == '"') { out.add("S:" + s.substring(begin + 1, i)); state = START; }
                    else if (c == 0) throw new IllegalStateException("unterminated string at " + begin);
                    break;
                default:
                    throw new AssertionError(state);
            }
        }
        return out;
    }

    static int pos;

    static long expr(List<String> t) {
        long v = term(t);
        while (pos < t.size() && (t.get(pos).equals("+") || t.get(pos).equals("-"))) {
            String op = t.get(pos++);
            long r = term(t);
            v = op.equals("+") ? v + r : v - r;
        }
        return v;
    }

    static long term(List<String> t) {
        long v = atom(t);
        while (pos < t.size() && (t.get(pos).equals("*") || t.get(pos).equals("/"))) {
            String op = t.get(pos++);
            long r = atom(t);
            v = op.equals("*") ? v * r : v / r;
        }
        return v;
    }

    static long atom(List<String> t) {
        String x = t.get(pos++);
        if (x.equals("(")) {
            long v = expr(t);
            pos++;
            return v;
        }
        if (x.equals("-")) return -atom(t);
        return Long.parseLong(x.substring(2));
    }

    static long eval(String s) {
        pos = 0;
        return expr(tokenize(s));
    }

    public static void main(String[] args) {
        System.out.println(tokenize("x1 = 42 + foo_bar*(7-3) \"hi there\" <= y"));
        System.out.println(eval("1 + 2 * 3 - (4 + 5) * 2"));
        System.out.println(eval("(100 / 7) * -3 + 12345 * 6789"));
        long acc = 0;
        for (int i = 0; i < 50; i++) acc += eval(i + " * (" + (i % 13) + " + 7) - " + (i / 3));
        System.out.println(acc);
        try {
            tokenize("a \"oops");
        } catch (IllegalStateException e) {
            System.out.println("caught " + e.getMessage());
        }
        try {
            eval("1 / (3 - 3)");
        } catch (ArithmeticException e) {
            System.out.println("caught " + e.getMessage());
        }
    }
}
