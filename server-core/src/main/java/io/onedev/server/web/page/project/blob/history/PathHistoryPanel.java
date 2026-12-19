package io.onedev.server.web.page.project.blob.history;

import static io.onedev.server.web.translation.Translation._T;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import jakarta.inject.Inject;

import org.apache.wicket.ajax.AjaxRequestTarget;
import org.apache.wicket.ajax.markup.html.AjaxLink;
import org.apache.wicket.behavior.AttributeAppender;
import org.apache.wicket.markup.html.WebMarkupContainer;
import org.apache.wicket.markup.html.basic.Label;
import org.apache.wicket.markup.html.link.ExternalLink;
import org.apache.wicket.markup.html.list.ListItem;
import org.apache.wicket.markup.html.list.ListView;
import org.apache.wicket.markup.html.panel.Panel;
import org.apache.wicket.model.LoadableDetachableModel;
import org.apache.wicket.model.Model;
import org.apache.wicket.request.mapper.parameter.PageParameters;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.revwalk.RevCommit;
import org.jspecify.annotations.Nullable;

import io.onedev.server.git.BlobIdent;
import io.onedev.server.git.GitUtils;
import io.onedev.server.git.command.LogCommand;
import io.onedev.server.git.command.LogCommit;
import io.onedev.server.git.command.RevListOptions;
import io.onedev.server.git.service.GitService;
import io.onedev.server.git.service.RefFacade;
import io.onedev.server.model.Project;
import io.onedev.server.service.IssueService;
import io.onedev.server.service.ProjectService;
import io.onedev.server.util.DateUtils;
import io.onedev.server.web.component.link.ViewStateAwarePageLink;
import io.onedev.server.web.page.project.blob.ProjectBlobPage;
import io.onedev.server.web.page.project.commits.CommitDetailPage;
import io.onedev.server.web.page.project.commits.ProjectCommitsPage;
import io.onedev.server.web.page.project.issues.detail.IssueDetailPage;

public abstract class PathHistoryPanel extends Panel {

	private static final int PAGE_SIZE = 50;

	@Inject
	private GitService gitService;

	@Inject
	private IssueService issueService;

	@Inject
	private ProjectService projectService;

	private final Long projectId;

	private final String revision;

	@Nullable
	private final String refName;

	@Nullable
	private final String path;

	private final boolean isTree;

	private int limit = PAGE_SIZE;

	private record HistoryContext(
			String headHash,
			String headRef,
			@Nullable String currentCommitHash,
			Set<String> newerHashes) {

		int newerCount() {
			return newerHashes.size();
		}

	}

	private final LoadableDetachableModel<HistoryContext> historyContextModel = new LoadableDetachableModel<>() {

		@Override
		protected HistoryContext load() {
			Project project = projectService.load(projectId);
			String headHash = revision;
			String headRef = refName != null ? refName : revision;

			boolean isBranchOrTag = refName != null
					&& (project.getBranchRef(refName) != null || project.getTagRef(refName) != null);

			if (!isBranchOrTag) {
				ObjectId currentId = ObjectId.fromString(revision);
				RevCommit currentCommit = project.getRevCommit(currentId, false);
				int currentTime = currentCommit != null ? currentCommit.getCommitTime() : 0;

				String defaultBranch = project.getDefaultBranch();
				RefFacade bestBranch = null;
				int bestTime = Integer.MIN_VALUE;

				for (RefFacade ref : project.getBranchRefs()) {
					if (!(ref.getPeeledObj() instanceof RevCommit tipCommit))
						continue;
					String branchName = GitUtils.ref2branch(ref.getName());
					if (tipCommit.getCommitTime() < currentTime && !tipCommit.equals(currentId))
						continue;
					if (!tipCommit.equals(currentId)
							&& !gitService.isMergedInto(project, null, currentId, tipCommit.copy()))
						continue;
					if (branchName.equals(defaultBranch)) {
						bestBranch = ref;
						break;
					}
					if (tipCommit.getCommitTime() > bestTime) {
						bestBranch = ref;
						bestTime = tipCommit.getCommitTime();
					}
				}

				if (bestBranch != null) {
					headHash = bestBranch.getPeeledObj().name();
					headRef = GitUtils.ref2branch(bestBranch.getName());
				}
			}

			RevListOptions currentOpts = new RevListOptions()
					.revisions(List.of(revision))
					.count(1);
			if (path != null)
				currentOpts.paths(List.of(path));
			List<String> currentHashes = gitService.revList(project, currentOpts);
			String currentCommitHash = currentHashes.isEmpty() ? null : currentHashes.get(0);

			Set<String> newerHashes = Set.of();
			if (!headHash.equals(revision)) {
				RevListOptions newerOpts = new RevListOptions()
						.revisions(List.of(headHash, "^" + revision));
				if (path != null)
					newerOpts.paths(List.of(path));
				newerHashes = new HashSet<>(gitService.revList(project, newerOpts));
			}

			return new HistoryContext(headHash, headRef, currentCommitHash, newerHashes);
		}

	};

	private final LoadableDetachableModel<List<LogCommit>> commitsModel = new LoadableDetachableModel<>() {

		@Override
		protected List<LogCommit> load() {
			Project project = projectService.load(projectId);
			HistoryContext ctx = historyContextModel.getObject();
			int effectiveLimit = getEffectiveLimit(ctx);
			RevListOptions options = new RevListOptions()
					.revisions(List.of(ctx.headHash()))
					.count(effectiveLimit + 1);
			if (path != null)
				options.paths(List.of(path));
			return gitService.log(project, options, EnumSet.of(
					LogCommand.Field.AUTHOR,
					LogCommand.Field.COMMIT_DATE,
					LogCommand.Field.SUBJECT,
					LogCommand.Field.BODY));
		}

	};

	public PathHistoryPanel(String id, Long projectId, String revision, @Nullable String refName,
			@Nullable String path, boolean isTree) {
		super(id);
		this.projectId = projectId;
		this.revision = revision;
		this.refName = refName;
		this.path = path;
		this.isTree = isTree;
		setOutputMarkupId(true);
	}

	private int getEffectiveLimit(HistoryContext ctx) {
		return Math.max(limit, ctx.newerCount() + PAGE_SIZE / 2);
	}

	@Override
	protected void onInitialize() {
		super.onInitialize();

		HistoryContext initialCtx = historyContextModel.getObject();
		add(new Label("pathLabel", path != null ? path : _T("Repository root")));
		add(new Label("countLabel", () -> {
			HistoryContext ctx = historyContextModel.getObject();
			int effectiveLimit = getEffectiveLimit(ctx);
			List<LogCommit> all = commitsModel.getObject();
			boolean hasMore = all.size() > effectiveLimit;
			int shown = hasMore ? effectiveLimit : all.size();
			return hasMore ? shown + "+" : String.valueOf(shown);
		}));

		add(new Label("newerBadge", () -> {
			int newer = historyContextModel.getObject().newerCount();
			return newer > 0 ? newer + " " + _T("newer") : "";
		}) {

			@Override
			protected void onConfigure() {
				super.onConfigure();
				setVisible(historyContextModel.getObject().newerCount() > 0);
			}

		});

		Project project = projectService.load(projectId);
		int mode = isTree ? FileMode.TREE.getBits() : FileMode.REGULAR_FILE.getBits();
		BlobIdent latestIdent = new BlobIdent(initialCtx.headRef(), path, mode);
		add(new ViewStateAwarePageLink<Void>("latestLink", ProjectBlobPage.class,
				ProjectBlobPage.paramsOf(project, latestIdent)) {

			@Override
			protected void onConfigure() {
				super.onConfigure();
				setVisible(historyContextModel.getObject().newerCount() > 0);
			}

		});

		String query = path != null ? String.format("path(%s)", path) : null;
		add(new ViewStateAwarePageLink<Void>("fullHistory", ProjectCommitsPage.class,
				ProjectCommitsPage.paramsOf(project, query, initialCtx.headHash())));

		add(new AjaxLink<Void>("close") {

			@Override
			public void onClick(AjaxRequestTarget target) {
				onClose(target);
			}

		});

		add(new WebMarkupContainer("empty") {

			@Override
			protected void onConfigure() {
				super.onConfigure();
				setVisible(commitsModel.getObject().isEmpty());
			}

		});

		WebMarkupContainer listContainer = new WebMarkupContainer("list") {

			@Override
			protected void onConfigure() {
				super.onConfigure();
				setVisible(!commitsModel.getObject().isEmpty());
			}

		};
		add(listContainer);

		listContainer.add(new ListView<LogCommit>("commits", new LoadableDetachableModel<List<LogCommit>>() {

			@Override
			protected List<LogCommit> load() {
				int effectiveLimit = getEffectiveLimit(historyContextModel.getObject());
				List<LogCommit> all = commitsModel.getObject();
				return all.size() > effectiveLimit ? all.subList(0, effectiveLimit) : all;
			}

		}) {

			@Override
			protected void populateItem(ListItem<LogCommit> item) {
				LogCommit commit = item.getModelObject();
				HistoryContext ctx = historyContextModel.getObject();
				Project currentProject = projectService.load(projectId);

				boolean isCurrent = ctx.currentCommitHash() != null
						&& commit.getHash().equals(ctx.currentCommitHash());
				boolean isNewer = !isCurrent && ctx.newerHashes().contains(commit.getHash());
				if (isCurrent) {
					item.add(AttributeAppender.append("class", "current"));
					item.add(AttributeAppender.append("title", _T("Currently viewing this revision")));
				} else if (isNewer) {
					item.add(AttributeAppender.append("class", "newer"));
				}

				String subject = commit.getSubject() != null && !commit.getSubject().isEmpty()
						? commit.getSubject()
						: _T("(no commit message)");
				String fullMessage = commit.getBody() != null && !commit.getBody().isEmpty()
						? subject + "\n" + commit.getBody()
						: subject;
				CommitProvenance provenance = CommitProvenance.parse(fullMessage, currentProject.getKey());

				CommitDetailPage.State commitState = new CommitDetailPage.State();
				commitState.revision = commit.getHash();
				commitState.pathFilter = path;
				PageParameters commitParams = CommitDetailPage.paramsOf(currentProject, commitState);

				ViewStateAwarePageLink<Void> hashLink = new ViewStateAwarePageLink<>(
						"hashLink", CommitDetailPage.class, commitParams);
				hashLink.add(AttributeAppender.append("title", commit.getHash()));
				hashLink.setBody(Model.of(GitUtils.abbreviateSHA(commit.getHash())));
				item.add(hashLink);

				if (path != null && !isTree && !isCurrent) {
					BlobIdent blobIdent = new BlobIdent(commit.getHash(), path, FileMode.REGULAR_FILE.getBits());
					item.add(new ViewStateAwarePageLink<Void>("viewFile", ProjectBlobPage.class,
							ProjectBlobPage.paramsOf(currentProject, blobIdent)));
				} else {
					item.add(new WebMarkupContainer("viewFile").setVisible(false));
				}

				Label dateLabel;
				if (commit.getCommitDate() != null) {
					dateLabel = new Label("date", DateUtils.formatDate(commit.getCommitDate()));
					dateLabel.add(AttributeAppender.append("data-tippy-content",
							DateUtils.formatDateTime(commit.getCommitDate())));
				} else {
					dateLabel = new Label("date", "");
				}
				item.add(dateLabel);

				String authorName = commit.getAuthor() != null ? commit.getAuthor().getName() : "";
				Label authorLabel = new Label("author", authorName);
				if (!authorName.isEmpty())
					authorLabel.add(AttributeAppender.append("title", authorName));
				item.add(authorLabel);

				String agent = provenance.getAgent();
				String agentSession = provenance.getAgentSession();
				Label agentLabel = new Label("agent", agent != null ? agent : "");
				if (agent != null && agentSession != null)
					agentLabel.add(AttributeAppender.append("title", agent + " — session " + agentSession));
				else if (agent != null)
					agentLabel.add(AttributeAppender.append("title", agent));
				else if (agentSession != null)
					agentLabel.add(AttributeAppender.append("title", "session " + agentSession));
				item.add(agentLabel);

				item.add(new ListView<Long>("issues", provenance.getIssueNumbers()) {

					@Override
					protected void populateItem(ListItem<Long> issueItem) {
						Long number = issueItem.getModelObject();
						Project issueProject = projectService.load(projectId);
						String label = "#" + number;
						if (issueService.find(issueProject, number) != null) {
							ViewStateAwarePageLink<Void> issueLink = new ViewStateAwarePageLink<>(
									"issueLink", IssueDetailPage.class, IssueDetailPage.paramsOf(issueProject, number));
							issueLink.setBody(Model.of(label));
							issueItem.add(issueLink);
							issueItem.add(new WebMarkupContainer("issueText").setVisible(false));
						} else {
							issueItem.add(new WebMarkupContainer("issueLink").setVisible(false));
							issueItem.add(new Label("issueText", label));
						}
					}

				});

				String transcriptUrl = provenance.getTranscriptUrl();
				if (transcriptUrl != null) {
					item.add(new ExternalLink("transcriptLink", transcriptUrl));
				} else {
					item.add(new WebMarkupContainer("transcriptLink").setVisible(false));
				}

				ViewStateAwarePageLink<Void> subjectLink = new ViewStateAwarePageLink<>(
						"subjectLink", CommitDetailPage.class, commitParams);
				subjectLink.add(AttributeAppender.append("title", subject));
				subjectLink.setBody(Model.of(subject));
				item.add(subjectLink);
			}

		});

		WebMarkupContainer loadMoreContainer = new WebMarkupContainer("loadMoreContainer") {

			@Override
			protected void onConfigure() {
				super.onConfigure();
				int effectiveLimit = getEffectiveLimit(historyContextModel.getObject());
				setVisible(commitsModel.getObject().size() > effectiveLimit);
			}

		};
		add(loadMoreContainer);

		loadMoreContainer.add(new AjaxLink<Void>("loadMore") {

			@Override
			public void onClick(AjaxRequestTarget target) {
				limit = getEffectiveLimit(historyContextModel.getObject()) + PAGE_SIZE;
				commitsModel.detach();
				target.add(PathHistoryPanel.this);
			}

		});
	}

	@Override
	protected void onDetach() {
		commitsModel.detach();
		historyContextModel.detach();
		super.onDetach();
	}

	protected abstract void onClose(AjaxRequestTarget target);

}
