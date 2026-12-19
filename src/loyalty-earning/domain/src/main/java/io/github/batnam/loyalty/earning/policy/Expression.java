package io.github.batnam.loyalty.earning.policy;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Typed expression over named, supplied facts only. A null result means UNKNOWN. */
public final class Expression {
    public enum Type { NUMBER, TEXT, BOOLEAN }

    private final Type type;
    private final String unit;
    private final Function<Map<String, ?>, Object> operation;

    private Expression(Type type, Function<Map<String, ?>, Object> operation) {
        this(type, null, operation);
    }

    private Expression(Type type, String unit, Function<Map<String, ?>, Object> operation) {
        this.unit = unit;
        this.type = type;
        this.operation = operation;
    }

    String unit() { return unit; }

    public Object evaluate(Map<String, ?> facts) {
        return operation.apply(facts);
    }

    public static Expression compile(String text, Map<String, Type> types, Type expected) {
        return compile(text, types, expected, 256);
    }

    public static Expression compile(String text, Map<String, Type> types, Type expected, int budget) {
        return compile(text, types, expected, budget, Map.of());
    }

    static Expression compile(String text, Map<String, Type> types, Type expected, int budget,
                              Map<String, String> units) {
        if (text == null || text.isBlank() || text.length() > 2048 || budget < 1 || budget > 256)
            throw new IllegalArgumentException("missing expression or invalid expression limit");
        Parser parser = new Parser(text, types, budget, units);
        Expression result = parser.parse(0);
        if (!parser.token.isEmpty()) throw parser.error("unexpected token");
        if (result.type != expected) throw parser.error("expected " + expected);
        return result;
    }

    private static Object typed(Object value, Type type, String name) {
        if (value == null) return null;
        if (type == Type.TEXT && value instanceof String || type == Type.BOOLEAN && value instanceof Boolean)
            return value;
        if (type == Type.NUMBER && value instanceof Number n) {
            BigDecimal number = new BigDecimal(n.toString());
            if (number.precision() <= 38 && Math.abs((long) number.scale()) <= 18) return number;
        }
        throw new IllegalArgumentException("wrong type or range for " + name);
    }

    private static final class Parser {
        private static final Pattern TOKEN = Pattern.compile(
                "[A-Za-z_][A-Za-z_0-9]*|[0-9]+(?:\\.[0-9]+)?|'[^'\\r\\n]*'|==|!=|>=|<=|&&|\\|\\||[!()<>+*/-]");
        private final String text;
        private final Map<String, Type> types;
        private final Map<String, String> units;
        private int offset;
        private int remaining;
        private String token;

        Parser(String text, Map<String, Type> types, int budget, Map<String, String> units) {
            this.units = units;
            this.text = text;
            this.types = types;
            remaining = budget;
            advance();
        }

        IllegalArgumentException error(String reason) {
            return new IllegalArgumentException(reason + " at column " + Math.max(1, offset - (token == null ? 0 : token.length()) + 1));
        }

        private void advance() {
            while (offset < text.length() && Character.isWhitespace(text.charAt(offset))) offset++;
            if (offset == text.length()) {
                token = "";
                return;
            }
            var matcher = TOKEN.matcher(text).region(offset, text.length());
            if (!matcher.lookingAt() || --remaining < 0) {
                token = "";
                throw error("invalid token or expression too complex");
            }
            token = matcher.group();
            offset = matcher.end();
        }

        private int precedence() {
            return switch (token) {
                case "||" -> 1;
                case "&&" -> 2;
                case "==", "!=", "<", ">", "<=", ">=" -> 3;
                case "+", "-" -> 4;
                case "*", "/" -> 5;
                default -> -1;
            };
        }

        Expression parse(int min) {
            Expression left = atom();
            while (precedence() >= min) {
                int priority = precedence();
                String op = token;
                advance();
                left = binary(left, op, parse(priority + 1));
            }
            return left;
        }

        private Expression atom() {
            String name = token;
            advance();
            if (name.equals("(")) {
                var expr = parse(0);
                if (!token.equals(")")) throw error("expected )");
                advance();
                return expr;
            }
            if (name.equals("!")) {
                var operand = atom();
                if (operand.type != Type.BOOLEAN) throw error("expected boolean");
                return new Expression(Type.BOOLEAN, facts -> {
                    Boolean value = (Boolean) operand.evaluate(facts);
                    return value == null ? null : !value;
                });
            }
            if (name.startsWith("'")) return new Expression(Type.TEXT, f -> name.substring(1, name.length() - 1));
            if (name.equals("true") || name.equals("false")) return new Expression(Type.BOOLEAN, f -> Boolean.valueOf(name));
            if (!name.isEmpty() && Character.isDigit(name.charAt(0))) {
                Object number = typed(new BigDecimal(name), Type.NUMBER, "literal");
                return new Expression(Type.NUMBER, f -> number);
            }
            Type type = types.get(name);
            if (type == null) throw error("unknown fact " + name);
            return new Expression(type, units.get(name), facts -> typed(facts.get(name), type, name));
        }

        // Literals have no unit until used with a typed quantity. A ratio is dimensionless.
        private String combine(String a, String op, String b) {
            if (op.equals("*")) {
                if (a == null) return b;
                if (b == null) return a;
                if (a.equals("SCALAR")) return b;
                if (b.equals("SCALAR")) return a;
                throw error("cannot multiply two measured quantities");
            }
            if (op.equals("/")) {
                if (b == null || b.equals("SCALAR")) return a;
                if (b.equals(a)) return "SCALAR";
                throw error("incompatible units in division");
            }
            if (a != null && b != null && !a.equals(b)) throw error("incompatible units");
            return a == null ? b : a;
        }

        private Expression binary(Expression left, String op, Expression right) {
            if (left.type != right.type) throw error("incompatible types for " + op);
            if (op.equals("&&") || op.equals("||")) {
                if (left.type != Type.BOOLEAN) throw error("expected boolean");
                boolean decisive = op.equals("||");
                return new Expression(Type.BOOLEAN, facts -> {
                    Object a = left.evaluate(facts);
                    if (Boolean.valueOf(decisive).equals(a)) return decisive;
                    Object b = right.evaluate(facts);
                    if (Boolean.valueOf(decisive).equals(b)) return decisive;
                    if (a == null || b == null) return null;
                    return !decisive;
                });
            }
            if (Set.of("+", "-", "*", "/").contains(op)) {
                if (left.type != Type.NUMBER) throw error("arithmetic requires numbers");
                return new Expression(Type.NUMBER, combine(left.unit, op, right.unit), facts -> {
                    BigDecimal a = (BigDecimal) left.evaluate(facts);
                    BigDecimal b = (BigDecimal) right.evaluate(facts);
                    if (a == null || b == null) return null;
                    return switch (op) {
                        case "+" -> a.add(b);
                        case "-" -> a.subtract(b);
                        case "*" -> a.multiply(b);
                        case "/" -> b.signum() == 0 ? null : a.divide(b, MathContext.DECIMAL128);
                        default -> throw new IllegalStateException(op);
                    };
                });
            }
            if (left.type == Type.NUMBER) combine(left.unit, op, right.unit);
            if (left.type != Type.NUMBER && !Set.of("==", "!=").contains(op))
                throw error("ordering requires numbers");
            return new Expression(Type.BOOLEAN, facts -> {
                Object a = left.evaluate(facts);
                Object b = right.evaluate(facts);
                if (a == null || b == null) return null;
                int cmp = a instanceof BigDecimal n ? n.compareTo((BigDecimal) b) : a.equals(b) ? 0 : 1;
                return switch (op) {
                    case "==" -> cmp == 0;
                    case "!=" -> cmp != 0;
                    case "<" -> cmp < 0;
                    case "<=" -> cmp <= 0;
                    case ">" -> cmp > 0;
                    case ">=" -> cmp >= 0;
                    default -> throw new IllegalStateException(op);
                };
            });
        }
    }
}
