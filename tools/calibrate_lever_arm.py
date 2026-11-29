#!/usr/bin/env python3
"""
Autocalibratge 3D del Lever Arm (antena HaX 1 / Reach M2 <-> centre òptic càmera)
a partir d'una reconstrucció OpenSfM (`reconstruction.json` de WebODM / NodeODX / MosaicEarth)
i del fitxer `session_raw.csv` exportat per MosaicEarth Capture Android.

Ús:
  python tools/calibrate_lever_arm.py --reconstruction reconstruction.json --csv session_raw.csv
  python tools/calibrate_lever_arm.py --reconstruction reconstruction.json --csv session_raw.csv --out-geo geo_refined.txt
  python tools/calibrate_lever_arm.py --self-test
"""
from __future__ import annotations

import argparse
import csv
import json
import math
import random
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

WGS84_A = 6378137.0
WGS84_E2 = 0.00669437999014

Vec3 = Tuple[float, float, float]
Mat3 = List[List[float]]


def rodrigues(r: Sequence[float]) -> Mat3:
    rx, ry, rz = float(r[0]), float(r[1]), float(r[2])
    theta = math.sqrt(rx * rx + ry * ry + rz * rz)
    if theta < 1e-12:
        return [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]]
    kx, ky, kz = rx / theta, ry / theta, rz / theta
    c = math.cos(theta)
    s = math.sin(theta)
    v = 1.0 - c
    return [
        [kx * kx * v + c, kx * ky * v - kz * s, kx * kz * v + ky * s],
        [ky * kx * v + kz * s, ky * ky * v + c, ky * kz * v - kx * s],
        [kz * kx * v - ky * s, kz * ky * v + kx * s, kz * kz * v + c],
    ]


def mat3_T(A: Mat3) -> Mat3:
    return [[A[c][r] for c in range(3)] for r in range(3)]


def mat3_mul(A: Mat3, B: Mat3) -> Mat3:
    return [
        [sum(A[i][k] * B[k][j] for k in range(3)) for j in range(3)]
        for i in range(3)
    ]


def mat3_vec(A: Mat3, v: Vec3) -> Vec3:
    return (
        A[0][0] * v[0] + A[0][1] * v[1] + A[0][2] * v[2],
        A[1][0] * v[0] + A[1][1] * v[1] + A[1][2] * v[2],
        A[2][0] * v[0] + A[2][1] * v[1] + A[2][2] * v[2],
    )


def vec_sub(a: Vec3, b: Vec3) -> Vec3:
    return (a[0] - b[0], a[1] - b[1], a[2] - b[2])


def vec_add(a: Vec3, b: Vec3) -> Vec3:
    return (a[0] + b[0], a[1] + b[1], a[2] + b[2])


def vec_scale(v: Vec3, s: float) -> Vec3:
    return (v[0] * s, v[1] * s, v[2] * s)


def vec_norm(v: Vec3) -> float:
    return math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])


def jacobi_max_eigenvector(M: List[List[float]]) -> List[float]:
    """Returns the unit eigenvector corresponding to the largest eigenvalue of a symmetric 4x4 matrix."""
    A = [row[:] for row in M]
    V = [[1.0 if i == j else 0.0 for j in range(4)] for i in range(4)]
    for _ in range(60):
        p, q, max_off = 0, 1, 0.0
        for i in range(4):
            for j in range(i + 1, 4):
                val = abs(A[i][j])
                if val > max_off:
                    max_off = val
                    p, q = i, j
        if max_off < 1e-14:
            break
        app, aqq, apq = A[p][p], A[q][q], A[p][q]
        phi = 0.5 * math.atan2(2.0 * apq, aqq - app)
        c, s = math.cos(phi), math.sin(phi)
        for i in range(4):
            if i != p and i != q:
                aip, aiq = A[i][p], A[i][q]
                A[i][p] = A[p][i] = c * aip - s * aiq
                A[i][q] = A[q][i] = s * aip + c * aiq
        A[p][p] = c * c * app - 2.0 * s * c * apq + s * s * aqq
        A[q][q] = s * s * app + 2.0 * s * c * apq + c * c * aqq
        A[p][q] = A[q][p] = 0.0
        for i in range(4):
            vip, viq = V[i][p], V[i][q]
            V[i][p] = c * vip - s * viq
            V[i][q] = s * vip + c * viq
    best_idx = max(range(4), key=lambda k: A[k][k])
    vec = [V[i][best_idx] for i in range(4)]
    n = math.sqrt(sum(x * x for x in vec))
    return [x / n for x in vec] if n > 0 else [1.0, 0.0, 0.0, 0.0]


def quat_to_mat3(q: Sequence[float]) -> Mat3:
    w, x, y, z = q
    return [
        [1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y)],
        [2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x)],
        [2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y)],
    ]


def solve_linear(A: List[List[float]], b: List[float]) -> List[float]:
    n = len(b)
    M = [A[i][:] + [b[i]] for i in range(n)]
    for col in range(n):
        piv = max(range(col, n), key=lambda r: abs(M[r][col]))
        M[col], M[piv] = M[piv], M[col]
        if abs(M[col][col]) < 1e-12:
            raise ValueError("Matriu singular: calen fotos amb més varietat d'orientacions (90°/inclinades).")
        div = M[col][col]
        for j in range(col, n + 1):
            M[col][j] /= div
        for r in range(n):
            if r != col:
                f = M[r][col]
                for j in range(col, n + 1):
                    M[r][j] -= f * M[col][j]
    return [M[i][n] for i in range(n)]


def horn_sim3(src: List[Vec3], dst: List[Vec3], weights: List[float]) -> Tuple[float, Mat3, Vec3]:
    """Weighted closed-form Sim(3) alignment: dst ~ s * R * src + t (Horn's quaternion method)."""
    wsum = sum(weights)
    mu_s = (
        sum(w * p[0] for w, p in zip(weights, src)) / wsum,
        sum(w * p[1] for w, p in zip(weights, src)) / wsum,
        sum(w * p[2] for w, p in zip(weights, src)) / wsum,
    )
    mu_d = (
        sum(w * p[0] for w, p in zip(weights, dst)) / wsum,
        sum(w * p[1] for w, p in zip(weights, dst)) / wsum,
        sum(w * p[2] for w, p in zip(weights, dst)) / wsum,
    )
    S = [[0.0] * 3 for _ in range(3)]
    var_s = 0.0
    cross_dot = 0.0
    for w, ps, pd in zip(weights, src, dst):
        ds = vec_sub(ps, mu_s)
        dd = vec_sub(pd, mu_d)
        var_s += w * (ds[0] * ds[0] + ds[1] * ds[1] + ds[2] * ds[2])
        for r in range(3):
            for c in range(3):
                S[r][c] += w * ds[r] * dd[c]

    Sxx, Sxy, Sxz = S[0]
    Syx, Syy, Syz = S[1]
    Szx, Szy, Szz = S[2]
    N = [
        [Sxx + Syy + Szz, Syz - Szy, Szx - Sxz, Sxy - Syx],
        [Syz - Szy, Sxx - Syy - Szz, Sxy + Syx, Szx + Sxz],
        [Szx - Sxz, Sxy + Syx, -Sxx + Syy - Szz, Syz + Szy],
        [Sxy - Syx, Szx + Sxz, Syz + Szy, -Sxx - Syy + Szz],
    ]
    q = jacobi_max_eigenvector(N)
    R = quat_to_mat3(q)
    for w, ps, pd in zip(weights, src, dst):
        ds = vec_sub(ps, mu_s)
        dd = vec_sub(pd, mu_d)
        rds = mat3_vec(R, ds)
        cross_dot += w * (rds[0] * dd[0] + rds[1] * dd[1] + rds[2] * dd[2])
    s = cross_dot / max(var_s, 1e-12)
    t = vec_sub(mu_d, vec_scale(mat3_vec(R, mu_s), s))
    return s, R, t


def geodetic_to_enu(lat: float, lon: float, alt: float, lat0: float, lon0: float, alt0: float) -> Vec3:
    lat0_r = math.radians(lat0)
    sin_l = math.sin(lat0_r)
    cos_l = max(1e-6, math.cos(lat0_r))
    denom = math.sqrt(1.0 - WGS84_E2 * sin_l * sin_l)
    n_rad = WGS84_A / denom
    m_rad = WGS84_A * (1.0 - WGS84_E2) / (denom ** 3)
    d_north = math.radians(lat - lat0) * (m_rad + alt0)
    d_east = math.radians(lon - lon0) * (n_rad + alt0) * cos_l
    d_up = alt - alt0
    return (d_east, d_north, d_up)


def enu_to_geodetic(enu: Vec3, lat0: float, lon0: float, alt0: float) -> Tuple[float, float, float]:
    lat0_r = math.radians(lat0)
    sin_l = math.sin(lat0_r)
    cos_l = max(1e-6, math.cos(lat0_r))
    denom = math.sqrt(1.0 - WGS84_E2 * sin_l * sin_l)
    n_rad = WGS84_A / denom
    m_rad = WGS84_A * (1.0 - WGS84_E2) / (denom ** 3)
    lat = lat0 + math.degrees(enu[1] / (m_rad + alt0))
    lon = lon0 + math.degrees(enu[0] / ((n_rad + alt0) * cos_l))
    alt = alt0 + enu[2]
    return lat, lon, alt


def solve_joint_lever_arm(
    cam_centers_sfm: List[Vec3],
    R_c2w_sfm: List[Mat3],
    ant_enu: List[Vec3],
    weights: List[float],
    iterations: int = 12,
) -> Tuple[float, Mat3, Vec3, Vec3, float, float]:
    """
    Jointly estimates Sim(3) `(s, R, t)` and camera-frame lever arm `b_cam` minimizing:
      sum_i w_i * || A_i - (s * R * C_i + t + R * R_c2w_i * b_cam) ||^2
    Returns `(s, R, t, b_cam, rmse_before_m, rmse_after_m)`.
    """
    assert len(cam_centers_sfm) >= 6, "Calen com a mínim 6 imatges orientades amb diverses rotacions."
    s0, R0, t0 = horn_sim3(cam_centers_sfm, ant_enu, weights)
    rmse_before = math.sqrt(
        sum(
            vec_norm(vec_sub(ant, vec_add(vec_scale(mat3_vec(R0, c), s0), t0))) ** 2
            for c, ant in zip(cam_centers_sfm, ant_enu)
        )
        / len(cam_centers_sfm)
    )

    s, R, t = s0, R0, t0
    b_cam: Vec3 = (0.0, 0.0, 0.0)
    for _ in range(iterations):
        # 1. Solve 6x6 weighted linear LS for (t, b_cam) given (s, R)
        ATA = [[0.0] * 6 for _ in range(6)]
        ATy = [0.0] * 6
        for c, Rc2w, ant, w in zip(cam_centers_sfm, R_c2w_sfm, ant_enu, weights):
            Q = mat3_mul(R, Rc2w)
            rhs = vec_sub(ant, vec_scale(mat3_vec(R, c), s))
            for row_idx in range(3):
                row_J = [
                    1.0 if row_idx == 0 else 0.0,
                    1.0 if row_idx == 1 else 0.0,
                    1.0 if row_idx == 2 else 0.0,
                    Q[row_idx][0],
                    Q[row_idx][1],
                    Q[row_idx][2],
                ]
                val = rhs[row_idx]
                for i in range(6):
                    ATy[i] += w * row_J[i] * val
                    for j in range(6):
                        ATA[i][j] += w * row_J[i] * row_J[j]
        sol = solve_linear(ATA, ATy)
        t = (sol[0], sol[1], sol[2])
        b_cam = (sol[3], sol[4], sol[5])

        # 2. Update Sim(3) (s, R, t) with antenna targets shifted by -Q*b_cam
        cam_targets = [
            vec_sub(ant, mat3_vec(mat3_mul(R, Rc2w), b_cam))
            for ant, Rc2w in zip(ant_enu, R_c2w_sfm)
        ]
        s, R, t = horn_sim3(cam_centers_sfm, cam_targets, weights)

    rmse_after = math.sqrt(
        sum(
            vec_norm(
                vec_sub(
                    ant,
                    vec_add(
                        vec_add(vec_scale(mat3_vec(R, c), s), t),
                        mat3_vec(mat3_mul(R, Rc2w), b_cam),
                    ),
                )
            )
            ** 2
            for c, Rc2w, ant in zip(cam_centers_sfm, R_c2w_sfm, ant_enu)
        )
        / len(cam_centers_sfm)
    )
    return s, R, t, b_cam, rmse_before, rmse_after


def load_opensfm_shots(reconstruction_path: Path) -> Dict[str, dict]:
    data = json.loads(reconstruction_path.read_text(encoding="utf-8"))
    if isinstance(data, list):
        best = max(data, key=lambda rec: len(rec.get("shots", {})))
        return best.get("shots", {})
    if isinstance(data, dict):
        return data.get("shots", {})
    raise ValueError("Format de reconstruction.json no reconegut.")


def self_test() -> None:
    rng = random.Random(42)
    true_b = (-0.012, -0.141, -0.036)  # antenna relative to camera in OpenSfM cam coords (m)
    lat0, lon0, alt0 = 42.368, 1.778, 1080.0
    true_R = rodrigues([0.04, -0.03, 0.25])
    true_s = 1.004
    true_t = (1.5, -2.2, 0.8)

    cam_sfm: List[Vec3] = []
    R_c2w_list: List[Mat3] = []
    ant_enu: List[Vec3] = []
    weights: List[float] = []
    for k in range(36):
        # Mix upright portrait, 90-deg rolled, pitched, and opposite-heading shots
        yaw = (k % 12) * (math.pi / 6.0)
        roll = (k // 12) * (math.pi / 2.2)
        pitch = ((k % 5) - 2) * 0.22
        Rc2w = mat3_mul(rodrigues([0.0, 0.0, yaw]), mat3_mul(rodrigues([pitch, 0.0, 0.0]), rodrigues([0.0, roll, 0.0])))
        c = (rng.uniform(-6, 6), rng.uniform(-6, 6), rng.uniform(0.5, 2.5))
        ant = vec_add(
            vec_add(vec_scale(mat3_vec(true_R, c), true_s), true_t),
            mat3_vec(mat3_mul(true_R, Rc2w), true_b),
        )
        cam_sfm.append(c)
        R_c2w_list.append(Rc2w)
        ant_enu.append(ant)
        weights.append(1.0)

    _, _, _, est_b, rmse0, rmse1 = solve_joint_lever_arm(cam_sfm, R_c2w_list, ant_enu, weights)
    err_mm = vec_norm(vec_sub(est_b, true_b)) * 1000.0
    assert err_mm < 0.1, f"Lever arm error too large: {err_mm:.4f} mm"
    assert rmse1 < 1e-6, f"Residual RMSE too large: {rmse1}"
    print(f"SELF-TEST PASS: RMSE {rmse0 * 100:.2f} cm -> {rmse1 * 1000:.4f} mm | max err {err_mm:.5f} mm")
    print(
        f"  Recovered HaX 1 Android values: "
        f"Alçada={-est_b[1]*1000:.1f} mm, Lat={-est_b[0]*1000:.1f} mm, Prof={-est_b[2]*1000:.1f} mm"
    )


def main() -> None:
    parser = argparse.ArgumentParser(description="Autocalibratge 3D del Lever Arm (HaX 1 + OpenSfM)")
    parser.add_argument("--reconstruction", type=Path, help="Ruta a reconstruction.json d'OpenSfM / WebODM")
    parser.add_argument("--csv", type=Path, help="Ruta a session_raw.csv exportat per MosaicEarth Capture")
    parser.add_argument("--out-geo", type=Path, help="Fitxer geo.txt refinat opcional")
    parser.add_argument("--self-test", action="store_true", help="Executa autoprova sintètica")
    args = parser.parse_args()

    if args.self_test:
        self_test()
        return

    if not args.reconstruction or not args.csv:
        parser.error("Cal especificar --reconstruction i --csv (o --self-test).")

    shots = load_opensfm_shots(args.reconstruction)
    rows: List[dict] = []
    with args.csv.open("r", encoding="utf-8") as fh:
        for row in csv.DictReader(fh):
            if row.get("filename") in shots:
                rows.append(row)

    fix_rows = [r for r in rows if r.get("fix_quality") == "4"]
    used_rows = fix_rows if len(fix_rows) >= 6 else rows
    if len(used_rows) < 6:
        raise SystemExit(f"Només s'han emparellat {len(used_rows)} fotos entre reconstruction.json i session_raw.csv (calen >= 6).")

    alt_col = "ant_h_ortho" if used_rows[0].get("alt_mode") == "ORTHOMETRIC" else "ant_h_ellip"
    lats = sorted(float(r["ant_lat"]) for r in used_rows)
    lons = sorted(float(r["ant_lon"]) for r in used_rows)
    alts = sorted(float(r[alt_col]) for r in used_rows)
    lat0, lon0, alt0 = lats[len(lats) // 2], lons[len(lons) // 2], alts[len(alts) // 2]

    cam_sfm: List[Vec3] = []
    R_c2w_list: List[Mat3] = []
    ant_enu: List[Vec3] = []
    weights: List[float] = []
    names: List[str] = []

    for r in used_rows:
        sh = shots[r["filename"]]
        R_w2c = rodrigues(sh["rotation"])
        R_c2w = mat3_T(R_w2c)
        t_sfm = tuple(float(x) for x in sh["translation"])
        c_sfm = vec_scale(mat3_vec(R_c2w, t_sfm), -1.0)
        enu = geodetic_to_enu(float(r["ant_lat"]), float(r["ant_lon"]), float(r[alt_col]), lat0, lon0, alt0)
        sigma = max(0.01, float(r.get("sigma_h_m") or 0.03))
        cam_sfm.append(c_sfm)
        R_c2w_list.append(R_c2w)
        ant_enu.append(enu)
        weights.append(1.0 / (sigma * sigma))
        names.append(r["filename"])

    s, R, t, b_cam, rmse0, rmse1 = solve_joint_lever_arm(cam_sfm, R_c2w_list, ant_enu, weights)
    print(f"Fotos usades: {len(used_rows)} (scale={s:.6f})")
    print(f"RMSE abans del calibratge (antena bruta):  {rmse0 * 100:.2f} cm")
    print(f"RMSE després del calibratge (centre òptic): {rmse1 * 100:.2f} cm")
    print()
    print("Vector Lever Arm en coordenades càmera OpenSfM [mm]:")
    print(f"  b_cam = ({b_cam[0]*1000:+.1f}, {b_cam[1]*1000:+.1f}, {b_cam[2]*1000:+.1f}) mm")
    print()
    print("Valors per introduir a MosaicEarth Capture (mòbil en vertical/portrait):")
    print(f"  Alçada mm (antena sobre lent):  {-b_cam[1] * 1000.0:.1f}")
    print(f"  Lat. mm   (lent a dreta ant.):  {-b_cam[0] * 1000.0:.1f}")
    print(f"  Prof. mm  (lent davant ant.):   {-b_cam[2] * 1000.0:.1f}")

    if args.out_geo:
        lines = ["EPSG:4326\n"]
        for r, c in zip(rows, [
            vec_scale(mat3_vec(mat3_T(rodrigues(shots[r0["filename"]]["rotation"])), tuple(shots[r0["filename"]]["translation"])), -1.0)
            for r0 in rows
        ]):
            cam_enu = vec_add(vec_scale(mat3_vec(R, c), s), t)
            c_lat, c_lon, c_alt = enu_to_geodetic(cam_enu, lat0, lon0, alt0)
            sh_m = max(0.01, float(r.get("sigma_h_m") or 0.02))
            sv_m = max(0.015, float(r.get("sigma_v_m") or 0.03))
            lines.append(f"{r['filename']} {c_lon:.9f} {c_lat:.9f} {c_alt:.4f} 0 0 0 {sh_m:.4f} {sv_m:.4f}\n")
        args.out_geo.write_text("".join(lines), encoding="utf-8")
        print(f"\nFitxer geo.txt refinat escrit a: {args.out_geo}")


if __name__ == "__main__":
    main()
