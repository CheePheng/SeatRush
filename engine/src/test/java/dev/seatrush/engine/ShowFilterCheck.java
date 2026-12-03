package dev.seatrush.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

/**
 * The statement check of ARCHITECTURE.md D10 and 6.3: every SQL statement that uses {@code :now}
 * (a show's own time) must also filter on {@code show_id = :showId}, or it would act on another
 * show's rows at the wrong time.
 *
 * <p>It reads source files, not running code, so it also sees statements no test runs. In Java
 * files it takes every string literal and text block, outside comments, and joins literals that
 * {@code +} puts together; a literal joined to anything else stands alone. In {@code .sql} files it
 * takes each statement up to a {@code ;}.
 *
 * <p>A statement is checked scope by scope: the statement itself, each subquery in brackets, each
 * branch of a {@code UNION}, {@code INTERSECT} or {@code EXCEPT}, and each statement after a
 * {@code ;}. Each scope that uses {@code :now} must have {@code show_id = :showId} (or {@code
 * x.show_id = :showId}) after its {@code WHERE} or {@code ON}. A scope's filter counts for no other
 * scope: not a subquery's for the statement around it, nor the other way round, nor one branch's
 * for another (the branches shared one scope until the review of M2). There is no exception: a
 * statement that only stores a show time, such as the ticket insert, names it otherwise
 * ({@code :issuedAtMs}). The check does not parse the logic of the {@code WHERE} clause; the
 * two-show test checks the behaviour.
 */
final class ShowFilterCheck {

	/** A statement found in a source file, at the line where its first literal starts. */
	record Statement(String file, int line, String sql) {

		@Override
		public String toString() {
			return this.file + ":" + this.line + " " + flat(this.sql);
		}

	}

	/** A scope of a statement that uses {@code :now} without the show filter. */
	record Violation(Statement statement, String scope) {

		@Override
		public String toString() {
			return this.statement.file() + ":" + this.statement.line() + " uses :now without show_id = :showId in: "
					+ flat(this.scope) + (flat(this.scope).equals(flat(this.statement.sql())) ? ""
							: " (one scope of: " + flat(this.statement.sql()) + ")");
		}

	}

	private static final Pattern NOW = Pattern.compile("(?<![\\w:]):now\\b");

	private static final Pattern SHOW_FILTER = Pattern
		.compile("(?<![\\w.])(?:\\w+\\.)?show_id\\s*=\\s*:showId\\b", Pattern.CASE_INSENSITIVE);

	private static final Pattern WHERE_OR_ON = Pattern.compile("\\b(?:WHERE|ON)\\b", Pattern.CASE_INSENSITIVE);

	private static final Pattern SUBQUERY_START = Pattern.compile("\\s*(?:SELECT|WITH|UPDATE|INSERT|DELETE)\\b",
			Pattern.CASE_INSENSITIVE);

	/** A set operation, which starts a new branch: a scope of its own. */
	private static final Pattern SET_OPERATION = Pattern.compile("(?:UNION|INTERSECT|EXCEPT)\\b",
			Pattern.CASE_INSENSITIVE);

	private ShowFilterCheck() {
	}

	/** The statements that use {@code :now} in the {@code .java} and {@code .sql} files under the roots. */
	static List<Statement> statementsUsingNow(List<Path> roots) throws IOException {
		List<Statement> found = new ArrayList<>();
		for (Path root : roots) {
			List<Path> files;
			try (Stream<Path> walk = Files.walk(root)) {
				files = walk.filter(Files::isRegularFile).sorted().toList();
			}
			for (Path file : files) {
				String name = root.relativize(file).toString().replace('\\', '/');
				String text = Files.readString(file, StandardCharsets.UTF_8);
				if (name.endsWith(".java")) {
					found.addAll(literals(name, text));
				}
				else if (name.endsWith(".sql")) {
					found.addAll(sqlStatements(name, text));
				}
			}
		}
		return found.stream().filter((statement) -> usesNow(statement.sql())).toList();
	}

	/** The violations among the statements: each scope that uses {@code :now} without the filter. */
	static List<Violation> violations(List<Statement> statements) {
		List<Violation> violations = new ArrayList<>();
		for (Statement statement : statements) {
			for (String scope : unfilteredScopes(statement.sql())) {
				violations.add(new Violation(statement, scope));
			}
		}
		return violations;
	}

	/** The scopes of one statement that use {@code :now} without the filter, as written. */
	static List<String> unfilteredScopes(String sql) {
		return scopes(sql).stream()
			.filter((scope) -> usesNow(scope.blanked()) && !filtered(scope.blanked()))
			.map(Scope::text)
			.toList();
	}

	/**
	 * A scope's own text: as written, and with quotes and comments blanked out, which is what the
	 * check reads.
	 */
	private record Scope(String text, String blanked) {
	}

	static boolean usesNow(String sql) {
		return NOW.matcher(blankQuotesAndComments(sql)).find();
	}

	/**
	 * The string literals and text blocks of a Java source, outside comments. Literals joined only by
	 * {@code +} come back as one; any other code ends the statement.
	 */
	static List<Statement> literals(String file, String source) {
		List<Statement> found = new ArrayList<>();
		StringBuilder statement = null;
		int statementLine = 0;
		boolean afterLiteral = false;
		boolean joining = false;
		int i = 0;
		int n = source.length();
		while (i < n) {
			char c = source.charAt(i);
			if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
				i = endOfLine(source, i);
				continue;
			}
			if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
				int end = source.indexOf("*/", i + 2);
				i = (end < 0) ? n : end + 2;
				continue;
			}
			if (Character.isWhitespace(c)) {
				i++;
				continue;
			}
			if (c == '"') {
				int start = i;
				StringBuilder literal = new StringBuilder();
				i = source.startsWith("\"\"\"", i) ? readTextBlock(source, i, literal) : readString(source, i, literal);
				if (statement != null && joining) {
					statement.append(literal);
				}
				else {
					add(found, file, statementLine, statement);
					statement = literal;
					statementLine = lineOf(source, start);
				}
				afterLiteral = true;
				joining = false;
				continue;
			}
			if (c == '+' && afterLiteral) {
				joining = true;
				afterLiteral = false;
				i++;
				continue;
			}
			if (c == '\'') {
				i = readCharLiteral(source, i);
			}
			else {
				i++;
			}
			add(found, file, statementLine, statement);
			statement = null;
			afterLiteral = false;
			joining = false;
		}
		add(found, file, statementLine, statement);
		return found;
	}

	private static void add(List<Statement> found, String file, int line, @Nullable StringBuilder statement) {
		if (statement != null) {
			found.add(new Statement(file, line, statement.toString()));
		}
	}

	/** The statements of a {@code .sql} file, split at each {@code ;} outside quotes and comments. */
	static List<Statement> sqlStatements(String file, String text) {
		String blanked = blankQuotesAndComments(text);
		List<Statement> found = new ArrayList<>();
		int start = 0;
		for (int i = 0; i <= blanked.length(); i++) {
			if (i == blanked.length() || blanked.charAt(i) == ';') {
				String statement = text.substring(start, i);
				if (!statement.isBlank()) {
					int offset = start + (statement.length() - statement.stripLeading().length());
					found.add(new Statement(file, lineOf(text, offset), statement.strip()));
				}
				start = i + 1;
			}
		}
		return found;
	}

	/**
	 * The statement and each bracketed subquery, each without the text of the subqueries inside it.
	 * A set operation ({@code UNION}, {@code INTERSECT}, {@code EXCEPT}) and a {@code ;} end the
	 * scope they are in and start the next, so each branch and each statement is a scope of its own.
	 * Branches that have brackets of their own are subqueries already. The structure is read from
	 * the blanked text, which has the same length as the original.
	 */
	private static List<Scope> scopes(String sql) {
		String blanked = blankQuotesAndComments(sql);
		List<Scope> scopes = new ArrayList<>();
		Deque<StringBuilder[]> open = new ArrayDeque<>();
		Deque<Boolean> brackets = new ArrayDeque<>();
		open.push(newScope());
		for (int i = 0; i < blanked.length(); i++) {
			char c = blanked.charAt(i);
			// Directly in a scope: not inside brackets that are not a subquery's.
			boolean inScope = brackets.isEmpty() || brackets.peek();
			if (inScope && (c == ';' || startsSetOperation(blanked, i))) {
				StringBuilder[] ended = open.pop();
				scopes.add(new Scope(ended[0].toString(), ended[1].toString()));
				open.push(newScope());
				if (c == ';') {
					continue;
				}
			}
			if (c == '(') {
				boolean isSubquery = SUBQUERY_START.matcher(blanked).region(i + 1, blanked.length()).lookingAt();
				brackets.push(isSubquery);
				if (isSubquery) {
					open.push(newScope());
					continue;
				}
			}
			else if (c == ')' && !brackets.isEmpty()) {
				boolean closesSubquery = brackets.pop();
				if (closesSubquery) {
					StringBuilder[] closed = open.pop();
					scopes.add(new Scope(closed[0].toString(), closed[1].toString()));
					open.peek()[0].append(" (subquery) ");
					open.peek()[1].append(" (subquery) ");
					continue;
				}
			}
			open.peek()[0].append(sql.charAt(i));
			open.peek()[1].append(c);
		}
		while (!open.isEmpty()) {
			StringBuilder[] closed = open.pop();
			scopes.add(new Scope(closed[0].toString(), closed[1].toString()));
		}
		return scopes;
	}

	/** The text as written, and blanked. */
	private static StringBuilder[] newScope() {
		return new StringBuilder[] { new StringBuilder(), new StringBuilder() };
	}

	/** Whether a set operation keyword starts at {@code i}, as a word of its own. */
	private static boolean startsSetOperation(String blanked, int i) {
		if (i > 0 && isWordCharacter(blanked.charAt(i - 1))) {
			return false;
		}
		return SET_OPERATION.matcher(blanked).region(i, blanked.length()).lookingAt();
	}

	private static boolean isWordCharacter(char c) {
		return Character.isLetterOrDigit(c) || c == '_';
	}

	private static boolean filtered(String scope) {
		Matcher where = WHERE_OR_ON.matcher(scope);
		return where.find() && SHOW_FILTER.matcher(scope).region(where.end(), scope.length()).find();
	}

	/**
	 * The SQL with the contents of quoted strings and identifiers, and comments, replaced by spaces,
	 * so that brackets, keywords and parameters inside them are not read.
	 */
	static String blankQuotesAndComments(String sql) {
		StringBuilder out = new StringBuilder(sql.length());
		int i = 0;
		int n = sql.length();
		while (i < n) {
			char c = sql.charAt(i);
			if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
				int end = endOfLine(sql, i);
				out.append(" ".repeat(end - i));
				i = end;
			}
			else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
				int close = sql.indexOf("*/", i + 2);
				int end = (close < 0) ? n : close + 2;
				out.append(" ".repeat(end - i));
				i = end;
			}
			else if (c == '\'' || c == '"') {
				int end = i + 1;
				while (end < n) {
					if (sql.charAt(end) == c) {
						if (end + 1 < n && sql.charAt(end + 1) == c) {
							end += 2;
							continue;
						}
						break;
					}
					end++;
				}
				end = Math.min(end + 1, n);
				out.append(c).append(" ".repeat(Math.max(0, end - i - 2))).append((end - i >= 2) ? String.valueOf(c) : "");
				i = end;
			}
			else {
				out.append(c);
				i++;
			}
		}
		return out.toString();
	}

	private static int readString(String source, int open, StringBuilder literal) {
		int i = open + 1;
		while (i < source.length()) {
			char c = source.charAt(i);
			if (c == '\\' && i + 1 < source.length()) {
				literal.append(unescape(source.charAt(i + 1)));
				i += 2;
				continue;
			}
			if (c == '"') {
				return i + 1;
			}
			literal.append(c);
			i++;
		}
		return i;
	}

	private static int readTextBlock(String source, int open, StringBuilder literal) {
		int i = endOfLine(source, open + 3) + 1;
		while (i < source.length()) {
			if (source.startsWith("\"\"\"", i)) {
				return i + 3;
			}
			char c = source.charAt(i);
			if (c == '\\' && i + 1 < source.length()) {
				char next = source.charAt(i + 1);
				if (next != '\n' && next != '\r') {
					literal.append(unescape(next));
				}
				i += 2;
				continue;
			}
			literal.append(c);
			i++;
		}
		return i;
	}

	private static int readCharLiteral(String source, int open) {
		int i = open + 1;
		while (i < source.length()) {
			char c = source.charAt(i);
			if (c == '\\') {
				i += 2;
				continue;
			}
			if (c == '\'') {
				return i + 1;
			}
			i++;
		}
		return i;
	}

	private static char unescape(char c) {
		return switch (c) {
			case 'n' -> '\n';
			case 't' -> '\t';
			case 'r' -> '\r';
			case 's' -> ' ';
			default -> c;
		};
	}

	private static int endOfLine(String text, int from) {
		int end = text.indexOf('\n', from);
		return (end < 0) ? text.length() : end;
	}

	private static int lineOf(String text, int index) {
		int line = 1;
		for (int i = 0; i < index; i++) {
			if (text.charAt(i) == '\n') {
				line++;
			}
		}
		return line;
	}

	static String flat(String sql) {
		return sql.strip().replaceAll("\\s+", " ");
	}

}
