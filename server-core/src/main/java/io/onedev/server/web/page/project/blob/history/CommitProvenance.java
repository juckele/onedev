package io.onedev.server.web.page.project.blob.history;

import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

public class CommitProvenance implements Serializable {

	@Serial
	private static final long serialVersionUID = 1L;

	private static final Pattern AGENT_TRAILER = Pattern.compile(
			"^\\s*Agent\\s*:\\s*(.+?)\\s*$", Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);

	private static final Pattern AGENT_SESSION_TRAILER = Pattern.compile(
			"^\\s*Agent-Session\\s*:\\s*(\\S+)\\s*$", Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);

	private static final Pattern CO_AUTHOR_TRAILER = Pattern.compile(
			"^\\s*Co-Authored-By\\s*:\\s*(.+?)\\s*$", Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);

	private static final Pattern TRANSCRIPT_TRAILER = Pattern.compile(
			"^\\s*Transcript(?:-Url)?\\s*:\\s*(\\S+)\\s*$", Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);

	private static final Pattern HASH_ISSUE_REF = Pattern.compile(
			"(?<!\\w)#(\\d+)\\b");

	private static final Pattern PR_PREFIX = Pattern.compile(
			"(?i)(?:pull\\s+request|\\bpr|\\bmerges\\s+pr)\\s+$");

	private static final List<String> AGENT_HINTS = List.of(
			"claude", "anthropic", "codex", "openai", "gemini", "google-jules", "jules",
			"copilot", "cursor", "devin", "windsurf", "opencode", "aider", "codegen");

	@Nullable
	private final String agent;

	@Nullable
	private final String agentSession;

	@Nullable
	private final String transcriptUrl;

	private final List<Long> issueNumbers;

	public CommitProvenance(@Nullable String agent, @Nullable String agentSession,
			@Nullable String transcriptUrl, List<Long> issueNumbers) {
		this.agent = agent;
		this.agentSession = agentSession;
		this.transcriptUrl = transcriptUrl;
		this.issueNumbers = issueNumbers;
	}

	public static CommitProvenance parse(@Nullable String fullMessage, @Nullable String projectKey) {
		if (fullMessage == null || fullMessage.isEmpty())
			return new CommitProvenance(null, null, null, List.of());

		String agent = parseAgent(fullMessage);
		String agentSession = parseAgentSession(fullMessage);
		String transcriptUrl = parseTranscriptUrl(fullMessage);
		List<Long> issues = parseIssueNumbers(fullMessage, projectKey);
		return new CommitProvenance(agent, agentSession, transcriptUrl, issues);
	}

	@Nullable
	private static String parseAgentSession(String message) {
		Matcher matcher = AGENT_SESSION_TRAILER.matcher(message);
		if (matcher.find())
			return matcher.group(1).trim();
		return null;
	}

	@Nullable
	private static String parseAgent(String message) {
		Matcher explicit = AGENT_TRAILER.matcher(message);
		if (explicit.find())
			return explicit.group(1).trim();

		Matcher coAuthor = CO_AUTHOR_TRAILER.matcher(message);
		while (coAuthor.find()) {
			String value = coAuthor.group(1).trim();
			String lower = value.toLowerCase(Locale.ROOT);
			for (String hint : AGENT_HINTS) {
				if (lower.contains(hint)) {
					int lt = value.indexOf('<');
					return (lt > 0 ? value.substring(0, lt) : value).trim();
				}
			}
		}
		return null;
	}

	@Nullable
	private static String parseTranscriptUrl(String message) {
		Matcher matcher = TRANSCRIPT_TRAILER.matcher(message);
		if (matcher.find()) {
			String url = matcher.group(1).trim();
			if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("/"))
				return url;
		}
		return null;
	}

	private static List<Long> parseIssueNumbers(String message, @Nullable String projectKey) {
		Set<Long> numbers = new LinkedHashSet<>();

		Matcher hashMatcher = HASH_ISSUE_REF.matcher(message);
		while (hashMatcher.find()) {
			int start = hashMatcher.start();
			String before = message.substring(Math.max(0, start - 20), start);
			if (PR_PREFIX.matcher(before).find())
				continue;
			numbers.add(Long.parseLong(hashMatcher.group(1)));
		}

		if (projectKey != null && !projectKey.isEmpty()) {
			Pattern keyPattern = Pattern.compile("\\b" + Pattern.quote(projectKey) + "-(\\d+)\\b");
			Matcher keyMatcher = keyPattern.matcher(message);
			while (keyMatcher.find())
				numbers.add(Long.parseLong(keyMatcher.group(1)));
		}

		return new ArrayList<>(numbers);
	}

	@Nullable
	public String getAgent() {
		return agent;
	}

	@Nullable
	public String getAgentSession() {
		return agentSession;
	}

	@Nullable
	public String getTranscriptUrl() {
		return transcriptUrl;
	}

	public List<Long> getIssueNumbers() {
		return issueNumbers;
	}

}
