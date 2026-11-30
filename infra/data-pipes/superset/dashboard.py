"""Builds the Onesa access dashboard in Superset, replacing the one an earlier run built.

Run inside the Superset container (`./dev.sh dashboard`), with ANALYTICS_URI naming the analytics
database and VIEWER_PASSWORD the read-only `viewer` login's password.
"""

import json
import os

from superset.app import create_app

DATABASE = "Onesa analytics"
SLUG = "onesa-access"
VIEWER_ROLE = "Dashboard viewer"

# A clinic's VHL reads carry the clinic certificate's name, which every group shares, so their
# group comes from the facility of the patient read.
ACCESS_SQL = """
SELECT a.recorded AS at,
       a.login,
       CASE WHEN a.login ~* '^vilay' THEN 'CHW'
            WHEN a.login ~* '^chanthason' THEN 'Nurse'
            WHEN a.login LIKE 'clinic-viewer%' THEN 'Clinic'
            ELSE 'Family' END AS persona,
       CASE WHEN n.number IS NOT NULL THEN 'Group ' || lpad(n.number, 2, '0')
            ELSE 'Demo' END AS codelab_group,
       COALESCE(substring(a.query FROM '/fhir/([A-Za-z]+)'), split_part(a.entity_reference, '/', 1)) AS record_type,
       a.interaction
FROM audit_event_flat a
LEFT JOIN (SELECT DISTINCT id, organization_id FROM patient_flat) p
       ON a.login LIKE 'clinic-viewer%' AND a.entity_reference = 'Patient/' || p.id
LEFT JOIN (SELECT DISTINCT id, name FROM organization_flat) o ON o.id = p.organization_id
CROSS JOIN LATERAL (
  SELECT CASE WHEN a.login LIKE 'clinic-viewer%' THEN substring(o.name FROM ' ([0-9]+)$')
              ELSE substring(a.login FROM '([0-9]+)$') END AS number
) n
WHERE a.login IS NOT NULL
"""

JOURNEY_SQL = """
SELECT o.name AS facility,
       COUNT(DISTINCT p.id) FILTER (WHERE p.birth_date > CURRENT_DATE - INTERVAL '5 years') AS children,
       COUNT(DISTINCT i.id) FILTER (WHERE i.primary_source) AS verified_doses,
       COUNT(DISTINCT c.id) FILTER (WHERE c.status = 'active') AS shares
FROM organization_flat o
JOIN patient_flat p ON p.organization_id = o.id
LEFT JOIN immunization_flat i ON i.patient_id = p.id
LEFT JOIN consent_flat c ON c.patient_id = p.id
GROUP BY o.name
"""

# Superset's "Last day" is yesterday; a codelab watches today.
LAST_24_HOURS = [
    {
        "clause": "WHERE",
        "expressionType": "SIMPLE",
        "subject": "at",
        "operator": "TEMPORAL_RANGE",
        "comparator": 'DATEADD(DATETIME("now"), -24, hour) : now',
    }
]

REQUESTS = {"expressionType": "SQL", "sqlExpression": "COUNT(*)", "label": "Requests"}

LABELS = {
    "login": "Login",
    "persona": "Persona",
    "codelab_group": "Codelab group",
    "record_type": "Record type",
    "facility": "Facility",
    "children": "Children",
    "verified_doses": "Verified or given doses",
    "shares": "VHL links",
}


def total(column, label):
    return {"expressionType": "SQL", "sqlExpression": f"SUM({column})", "label": label}


def charts(access, journey):
    """(name, dataset, form data, width, height) per chart, row by row."""
    return [
        [
            ("Children registered", journey, {"viz_type": "big_number_total", "metric": total("children", "Children")}, 3, 25),
            ("Doses verified or given", journey, {"viz_type": "big_number_total", "metric": total("verified_doses", "Doses")}, 3, 25),
            ("VHL links", journey, {"viz_type": "big_number_total", "metric": total("shares", "Links")}, 3, 25),
            ("Requests, last 24 hours", access, {"viz_type": "big_number_total", "metric": REQUESTS, "adhoc_filters": LAST_24_HOURS}, 3, 25),
        ],
        [
            (
                "Requests by persona, last 24 hours",
                access,
                {
                    "viz_type": "echarts_timeseries_bar",
                    "x_axis": "at",
                    "time_grain_sqla": "PT15M",
                    "metrics": [REQUESTS],
                    "groupby": ["persona"],
                    "adhoc_filters": LAST_24_HOURS,
                    "stack": "Stack",
                    "show_legend": True,
                    "rich_tooltip": True,
                    "row_limit": 10000,
                },
                8,
                50,
            ),
            (
                "Requests per codelab group",
                access,
                {
                    "viz_type": "echarts_timeseries_bar",
                    "x_axis": "codelab_group",
                    "x_axis_sort": "codelab_group",
                    "x_axis_sort_asc": True,
                    "metrics": [REQUESTS],
                    "groupby": [],
                    "adhoc_filters": [],
                    "row_limit": 100,
                },
                4,
                50,
            ),
        ],
        [
            (
                "Records accessed, by type",
                access,
                {
                    "viz_type": "echarts_timeseries_bar",
                    "x_axis": "record_type",
                    "x_axis_sort": "Requests",
                    "x_axis_sort_asc": True,
                    "orientation": "horizontal",
                    "metrics": [REQUESTS],
                    "groupby": [],
                    "adhoc_filters": [],
                    "row_limit": 50,
                },
                4,
                50,
            ),
            (
                "Who accessed what",
                access,
                {
                    "viz_type": "table",
                    "query_mode": "aggregate",
                    "groupby": ["login", "record_type"],
                    "metrics": [REQUESTS, {"expressionType": "SQL", "sqlExpression": "MAX(at)", "label": "Last access"}],
                    "timeseries_limit_metric": REQUESTS,
                    "order_desc": True,
                    "adhoc_filters": [],
                    "row_limit": 200,
                },
                8,
                50,
            ),
        ],
        [
            (
                "Journey progress per facility",
                journey,
                {
                    "viz_type": "table",
                    "query_mode": "raw",
                    "all_columns": ["facility", "children", "verified_doses", "shares"],
                    "order_by_cols": [json.dumps(["facility", True])],
                    "adhoc_filters": [],
                    "row_limit": 200,
                },
                12,
                50,
            ),
        ],
    ]


def layout(rows):
    """Superset's v2 dashboard layout: one grid row per list of (slice, width, height)."""
    position = {
        "DASHBOARD_VERSION_KEY": "v2",
        "ROOT_ID": {"type": "ROOT", "id": "ROOT_ID", "children": ["GRID_ID"]},
        "GRID_ID": {"type": "GRID", "id": "GRID_ID", "children": [], "parents": ["ROOT_ID"]},
        "HEADER_ID": {"type": "HEADER", "id": "HEADER_ID", "meta": {"text": "Onesa access and journeys"}},
    }
    for r, row in enumerate(rows):
        row_id = f"ROW-{r}"
        position["GRID_ID"]["children"].append(row_id)
        position[row_id] = {
            "type": "ROW",
            "id": row_id,
            "children": [],
            "parents": ["ROOT_ID", "GRID_ID"],
            "meta": {"background": "BACKGROUND_TRANSPARENT"},
        }
        for chart, width, height in row:
            chart_id = f"CHART-{chart.id}"
            position[row_id]["children"].append(chart_id)
            position[chart_id] = {
                "type": "CHART",
                "id": chart_id,
                "children": [],
                "parents": ["ROOT_ID", "GRID_ID", row_id],
                "meta": {"chartId": chart.id, "width": width, "height": height, "sliceName": chart.slice_name},
            }
    return position


def main():
    from superset import db, security_manager
    from superset.connectors.sqla.models import SqlaTable
    from superset.models.core import Database
    from superset.models.dashboard import Dashboard
    from superset.models.slice import Slice

    admin = security_manager.find_user(username=os.environ.get("SUPERSET_ADMIN_USERNAME", "admin"))

    database = db.session.query(Database).filter_by(database_name=DATABASE).one_or_none()
    if database is None:
        database = Database(database_name=DATABASE, expose_in_sqllab=True)
        db.session.add(database)
    database.set_sqlalchemy_uri(os.environ["ANALYTICS_URI"])
    db.session.flush()

    old = db.session.query(Dashboard).filter_by(slug=SLUG).one_or_none()
    if old is not None:
        for chart in list(old.slices):
            db.session.delete(chart)
        db.session.delete(old)
    for name in ("access_requests", "journey_progress"):
        for table in db.session.query(SqlaTable).filter_by(table_name=name, database_id=database.id):
            db.session.delete(table)
    db.session.flush()

    def dataset(name, sql, temporal=None):
        table = SqlaTable(table_name=name, schema="public", sql=sql, database=database, owners=[admin])
        db.session.add(table)
        db.session.flush()
        table.fetch_metadata()
        for column in table.columns:
            column.verbose_name = LABELS.get(column.column_name)
        if temporal:
            table.main_dttm_col = temporal
            for column in table.columns:
                column.is_dttm = column.column_name == temporal
        db.session.flush()
        return table

    access = dataset("access_requests", ACCESS_SQL, temporal="at")
    journey = dataset("journey_progress", JOURNEY_SQL)

    rows = []
    for row in charts(access, journey):
        placed = []
        for name, table, form, width, height in row:
            params = {"datasource": f"{table.id}__table", **form}
            chart = Slice(
                slice_name=name,
                viz_type=form["viz_type"],
                datasource_type="table",
                datasource_id=table.id,
                params=json.dumps(params),
                owners=[admin],
            )
            db.session.add(chart)
            placed.append((chart, width, height))
        db.session.flush()
        rows.append(placed)

    db.session.add(
        Dashboard(
            dashboard_title="Onesa access and journeys",
            slug=SLUG,
            published=True,
            owners=[admin],
            slices=[chart for row in rows for chart, _, _ in row],
            position_json=json.dumps(layout(rows)),
            json_metadata=json.dumps({"refresh_frequency": 300, "color_scheme": "supersetColors"}),
        )
    )

    viewer_role = security_manager.find_role(VIEWER_ROLE) or security_manager.add_role(VIEWER_ROLE)
    gamma = security_manager.find_role("Gamma")
    viewer_role.permissions = [
        permission
        for permission in gamma.permissions
        if not permission.permission.name.startswith(("can_write", "can_add", "can_edit", "can_delete"))
    ] + [security_manager.add_permission_view_menu("datasource_access", table.get_perm()) for table in (access, journey)]
    viewer = security_manager.find_user(username="viewer")
    if viewer is None:
        security_manager.add_user(
            "viewer", "Dashboard", "Viewer", "viewer@ohs.local", [viewer_role], password=os.environ["VIEWER_PASSWORD"]
        )
    else:
        viewer.roles = [viewer_role]
        security_manager.reset_password(viewer.id, os.environ["VIEWER_PASSWORD"])
    db.session.commit()
    print(f"Dashboard /superset/dashboard/{SLUG}/ with {sum(len(row) for row in rows)} charts; viewer login: viewer")


if __name__ == "__main__":
    with create_app().app_context():
        main()
