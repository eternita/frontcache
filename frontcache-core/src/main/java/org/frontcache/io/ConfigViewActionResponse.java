/*
 * Copyright 2018 Eternita
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.frontcache.io;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * An answer holding a config file, which may be its masked view (2.17.0).
 *
 * <p><b>A node that predates the {@code redacted} parameter ignores it and answers the raw file, without these
 * fields</b>: whoever asked for a masked view uses the content only when {@link #getRedacted()} is true.
 */
public abstract class ConfigViewActionResponse extends ActionResponse {

	@JsonInclude(JsonInclude.Include.NON_NULL)
	private Boolean redacted;

	@JsonInclude(JsonInclude.Include.NON_NULL)
	private List<String> masked;

	@JsonInclude(JsonInclude.Include.NON_NULL)
	private Integer commentsMasked;

	/** Whether the content is the masked view; null from a node that knows no such view, or was not asked for it. */
	public Boolean getRedacted() {
		return redacted;
	}

	public void setRedacted(Boolean redacted) {
		this.redacted = redacted;
	}

	/** Where something was masked outside comments - a setting's path, or a line and what it was - never a value. */
	public List<String> getMasked() {
		return masked;
	}

	public void setMasked(List<String> masked) {
		this.masked = masked;
	}

	/** How many places in comments were masked, which is best effort. */
	public Integer getCommentsMasked() {
		return commentsMasked;
	}

	public void setCommentsMasked(Integer commentsMasked) {
		this.commentsMasked = commentsMasked;
	}

	void masked(List<String> where, int inComments) {
		redacted = Boolean.TRUE;
		masked = where;
		commentsMasked = inComments;
	}
}
