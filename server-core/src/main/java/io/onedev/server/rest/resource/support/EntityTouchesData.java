package io.onedev.server.rest.resource.support;

import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

import org.apache.shiro.subject.Subject;
import org.jspecify.annotations.Nullable;

import io.onedev.server.rest.annotation.Api;
import io.onedev.server.security.SecurityUtils;
import jakarta.ws.rs.NotAcceptableException;

public class EntityTouchesData implements Serializable {

	@Serial
	private static final long serialVersionUID = 1L;

	@Api(order=100, description="Highest touch id scanned in this response; pass as the next 'after' cursor")
	private long lastTouchId;

	@Api(order=200, description="Touched entities ordered by ascending touch id")
	private List<TouchItem> items = new ArrayList<>();

	public EntityTouchesData() {
	}

	public EntityTouchesData(long lastTouchId, List<TouchItem> items) {
		this.lastTouchId = lastTouchId;
		this.items = items;
	}

	public long getLastTouchId() {
		return lastTouchId;
	}

	public void setLastTouchId(long lastTouchId) {
		this.lastTouchId = lastTouchId;
	}

	public List<TouchItem> getItems() {
		return items;
	}

	public void setItems(List<TouchItem> items) {
		this.items = items;
	}

	public static long normalizeAfter(@Nullable Long after) {
		long value = after != null ? after : 0L;
		if (value < 0)
			throw new NotAcceptableException("After cursor should not be negative");
		return value;
	}

	public static int normalizeCount(Subject subject, @Nullable Integer count) {
		int value = count != null ? count : RestConstants.MAX_PAGE_SIZE;
		if (value <= 0)
			throw new NotAcceptableException("Count should be greater than 0");
		if (!SecurityUtils.isAdministrator(subject) && value > RestConstants.MAX_PAGE_SIZE)
			throw new NotAcceptableException("Count should not be greater than " + RestConstants.MAX_PAGE_SIZE);
		return value;
	}

	public static class TouchItem implements Serializable {

		@Serial
		private static final long serialVersionUID = 1L;

		@Api(order=100, description="Monotonic touch cursor id")
		private Long touchId;

		@Api(order=200, description="ID of the touched entity")
		private Long entityId;

		public TouchItem() {
		}

		public TouchItem(Long touchId, Long entityId) {
			this.touchId = touchId;
			this.entityId = entityId;
		}

		public Long getTouchId() {
			return touchId;
		}

		public void setTouchId(Long touchId) {
			this.touchId = touchId;
		}

		public Long getEntityId() {
			return entityId;
		}

		public void setEntityId(Long entityId) {
			this.entityId = entityId;
		}

	}

}
