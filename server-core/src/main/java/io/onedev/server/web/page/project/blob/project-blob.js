onedev.server.projectBlob = {
	initResizableDrawer: function($drawer, handleSelector, cookieKey) {
		var height = Cookies.get(cookieKey);
		if (height)
			$drawer.outerHeight(height);

		$drawer.resizable({
			autoHide: false,
			handles: {"n": handleSelector},
			minHeight: 100,
			resize: function(e, ui) {
				var blobContentHeight = $(".project-blob>.blob-content").outerHeight();
				if (blobContentHeight < 150)
					$(this).resizable({maxHeight: ui.size.height});
			},
			stop: function(e, ui) {
				$(this).resizable({maxHeight: undefined});
				Cookies.set(cookieKey, ui.size.height, {expires: Infinity});
			}
		});
	},
	onDomReady: function(callback) {
		onedev.server.projectBlob.initResizableDrawer(
			$(".project-blob>.search-result"),
			"#search-result-resize-handle",
			"projectBlob.searchResult.height"
		);
		onedev.server.projectBlob.initResizableDrawer(
			$(".project-blob>.history-result"),
			"#history-result-resize-handle",
			"projectBlob.historyResult.height"
		);
					
		/*
		 * Do not use hotkey plugin here as otherwise codemirror search will not function 
		 * properly in readonly mode
		 */
		$(document).on("keydown", function(e) {
			if (e.ctrlKey || e.metaKey || e.altKey || e.shiftKey)
				return;
			if ($(".blob-content>.blob-edit").length != 0 
					|| $(".modal:visible").length != 0 
					|| onedev.server.util.canInput(e.target))
				return;

			if (e.keyCode == 66) { // 'b'
				var blameToggle = document.querySelector(".blob-view .blame-toggle:enabled");
				if (blameToggle)
					blameToggle.click();
			} else if (e.keyCode == 72) { // 'h'
				callback("toggleHistory");
			} else if (e.keyCode == 84) { // 't'
				callback("quickSearch");
			} else if (e.keyCode == 86) { // 'v'
				callback("advancedSearch");
			} else if (e.keyCode == 89) { // 'y'
				callback("permalink");
			}
		});
	} 
}
