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
package org.frontedge.mcp.catalog;

/** What became of a management action here - each has exactly one ({@link ToolCatalog#ACTIONS}). */
public enum ActionKind {

	/** A tool that leaves the node as it was. */
	READ,
	/** Changes a node: a tool only under the switch named as the scope the action needs. */
	WRITE,
	/** Answered as part of another tool. */
	FOLDED,
	/** Not offered, whatever the switches say. */
	NEVER
}
