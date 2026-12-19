package io.onedev.server.web.page.project.blob.history;

import static io.onedev.server.web.translation.Translation._T;

import java.util.EnumSet;
import java.util.List;

import jakarta.inject.Inject;

import org.apache.wicket.ajax.AjaxRequestTarget;
import org.apache.wicket.ajax.markup.html.AjaxLink;
import org.apache.wicket.behavior.AttributeAppender;
import org.apache.wicket.markup.html.WebMarkupContainer;
import org.apache.wicket.markup.html.basic.Label;
import org.apache.wicket.markup.html.list.ListItem;
import org.apache.wicket.markup.html.list.ListView;
import org.apache.wicket.markup.html.panel.Panel;
import org.apache.wicket.model.LoadableDetachableModel;
import org.apache.wicket.model.Model;
import org.apache.wicket.request.mapper.parameter.PageParameters;
import org.eclipse.jgit.lib.FileMode;
import org.jspecify.annotations.Nullable;

import io.onedev.server.git.BlobIdent;
import io.onedev.server.git.GitUtils;
import io.onedev.server.git.command.LogCommand;
import io.onedev.server.git.command.LogCommit;
import io.onedev.server.git.command.RevListOptions;
import io.onedev.server.git.service.GitService;
import io.onedev.server.model.Project;
import io.onedev.server.service.ProjectService;
import io.onedev.server.util.DateUtils;
import io.onedev.server.web.component.link.ViewStateAwarePageLink;
import io.onedev.server.web.page.project.blob.ProjectBlobPage;
import io.onedev.server.web.page.project.commits.CommitDetailPage;
import io.onedev.server.web.page.project.commits.ProjectCommitsPage;

public abstract class PathHistoryPanel extends Panel {

	private static final int PAGE_SIZE = 50;

	@Inject
	private GitService gitService;

	@Inject
	private ProjectService projectService;

	private final Long projectId;

	private final String revision;

	@Nullable
	private final String path;

	private final boolean isTree;

	private int limit = PAGE_SIZE;

	private final LoadableDetachableModel<List<LogCommit>> commitsModel = new LoadableDetachableModel<>() {

		@Override
		protected List<LogCommit> load() {
			Project project = projectService.load(projectId);
			RevListOptions options = new RevListOptions()
					.revisions(List.of(revision))
					.count(limit + 1);
			if (path != null)
				options.paths(List.of(path));
			return gitService.log(project, options, EnumSet.of(
					LogCommand.Field.AUTHOR,
					LogCommand.Field.COMMIT_DATE,
					LogCommand.Field.SUBJECT));
		}

	};

	public PathHistoryPanel(String id, Long projectId, String revision, @Nullable String path, boolean isTree) {
		super(id);
		this.projectId = projectId;
		this.revision = revision;
		this.path = path;
		this.isTree = isTree;
		setOutputMarkupId(true);
	}

	@Override
	protected void onInitialize() {
		super.onInitialize();

		add(new Label("pathLabel", path != null ? path : _T("Repository root")));
		add(new Label("countLabel", () -> {
			List<LogCommit> all = commitsModel.getObject();
			boolean hasMore = all.size() > limit;
			int shown = hasMore ? limit : all.size();
			return hasMore ? shown + "+" : String.valueOf(shown);
		}));

		Project project = projectService.load(projectId);
		String query = path != null ? String.format("path(%s)", path) : null;
		add(new ViewStateAwarePageLink<Void>("fullHistory", ProjectCommitsPage.class,
				ProjectCommitsPage.paramsOf(project, query, revision)));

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
				List<LogCommit> all = commitsModel.getObject();
				return all.size() > limit ? all.subList(0, limit) : all;
			}

		}) {

			@Override
			protected void populateItem(ListItem<LogCommit> item) {
				LogCommit commit = item.getModelObject();
				Project currentProject = projectService.load(projectId);

				String subject = commit.getSubject() != null && !commit.getSubject().isEmpty()
						? commit.getSubject()
						: _T("(no commit message)");

				CommitDetailPage.State commitState = new CommitDetailPage.State();
				commitState.revision = commit.getHash();
				commitState.pathFilter = path;
				PageParameters commitParams = CommitDetailPage.paramsOf(currentProject, commitState);

				ViewStateAwarePageLink<Void> hashLink = new ViewStateAwarePageLink<>(
						"hashLink", CommitDetailPage.class, commitParams);
				hashLink.add(AttributeAppender.append("title", commit.getHash()));
				hashLink.setBody(Model.of(GitUtils.abbreviateSHA(commit.getHash())));
				item.add(hashLink);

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

				if (path != null && !isTree) {
					BlobIdent blobIdent = new BlobIdent(commit.getHash(), path, FileMode.REGULAR_FILE.getBits());
					item.add(new ViewStateAwarePageLink<Void>("viewFile", ProjectBlobPage.class,
							ProjectBlobPage.paramsOf(currentProject, blobIdent)));
				} else {
					item.add(new WebMarkupContainer("viewFile").setVisible(false));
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
				setVisible(commitsModel.getObject().size() > limit);
			}

		};
		add(loadMoreContainer);

		loadMoreContainer.add(new AjaxLink<Void>("loadMore") {

			@Override
			public void onClick(AjaxRequestTarget target) {
				limit += PAGE_SIZE;
				commitsModel.detach();
				target.add(PathHistoryPanel.this);
			}

		});
	}

	@Override
	protected void onDetach() {
		commitsModel.detach();
		super.onDetach();
	}

	protected abstract void onClose(AjaxRequestTarget target);

}
