#
# OpenMCS Licence Information : AGPL-3.0-or-later
#

"""The browser checks: the tab of the dispatcher page that holds a form, opened before the form is used."""


def open_tab(page, form):
    """Shows the tab with the element of this id, as the operator does."""
    tab = page.locator(f"#{form}").evaluate("e => e.closest('[role=tabpanel]').getAttribute('aria-labelledby')")
    page.click("#" + tab)
