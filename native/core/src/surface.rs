//! WPF owns the window and mapping for the entire lifetime of this adapter.
//! Wrap the existing tightly packed BGRA view as a D3D9 system texture and
//! upload into the render target shared with D3DImage under its UI lock.
use std::{ffi::c_void, ptr};
use windows::{
    core::Interface,
    Win32::{
        Foundation::{BOOL, HANDLE, HWND},
        Graphics::Direct3D9::*,
    },
};

pub struct Surface {
    source: IDirect3DSurface9,
    target: IDirect3DSurface9,
    device: IDirect3DDevice9Ex,
}

unsafe fn create(hwnd: HWND, pixels: *mut c_void, w: u32, h: u32) -> Option<Surface> {
    let api = Direct3DCreate9Ex(D3D_SDK_VERSION).ok()?;
    let mut params = D3DPRESENT_PARAMETERS {
        Windowed: BOOL(1),
        hDeviceWindow: hwnd,
        SwapEffect: D3DSWAPEFFECT_DISCARD,
        BackBufferWidth: 1,
        BackBufferHeight: 1,
        BackBufferCount: 1,
        PresentationInterval: D3DPRESENT_INTERVAL_IMMEDIATE as u32,
        ..Default::default()
    };
    let flags =
        D3DCREATE_MULTITHREADED | D3DCREATE_FPU_PRESERVE | D3DCREATE_HARDWARE_VERTEXPROCESSING;
    let mut device = None;
    api.CreateDeviceEx(
        0,
        D3DDEVTYPE_HAL,
        hwnd,
        flags as u32,
        &mut params,
        ptr::null_mut(),
        &mut device,
    )
    .ok()?;
    let device = device?;
    let mut address = HANDLE(pixels);
    let mut upload = None;
    device
        .CreateTexture(
            w,
            h,
            1,
            0,
            D3DFMT_X8R8G8B8,
            D3DPOOL_SYSTEMMEM,
            &mut upload,
            &mut address,
        )
        .ok()?;
    let source = upload?.GetSurfaceLevel(0).ok()?;
    let mut dest = None;
    device
        .CreateRenderTarget(
            w,
            h,
            D3DFMT_X8R8G8B8,
            D3DMULTISAMPLE_NONE,
            0,
            false,
            &mut dest,
            ptr::null_mut(),
        )
        .ok()?;
    Some(Surface {
        source,
        target: dest?,
        device,
    })
}

/// # Safety
/// HWND and the mapped, tightly packed width*height*4 bytes must remain
/// valid on the owning dispatcher thread through ll_surface_close.
#[no_mangle]
pub unsafe extern "C" fn ll_surface_open(
    window: *mut c_void,
    pixels: *mut c_void,
    w: u32,
    h: u32,
) -> *mut Surface {
    if window.is_null()
        || pixels.is_null()
        || w == 0
        || h == 0
        || w > 4096
        || h > 4096
        || w * h > 8388608
    {
        return ptr::null_mut();
    }
    create(HWND(window), pixels, w, h)
        .map(|s| Box::into_raw(Box::new(s)))
        .unwrap_or(ptr::null_mut())
}

/// # Safety
/// Call under D3DImage.Lock with a live adapter. The returned interface
/// is borrowed until close, and WPF takes its own reference.
#[no_mangle]
pub unsafe extern "C" fn ll_surface_upload(surface: *mut Surface) -> *mut c_void {
    let Some(s) = surface.as_ref() else {
        return ptr::null_mut();
    };
    if s.device
        .UpdateSurface(&s.source, ptr::null(), &s.target, ptr::null())
        .is_err()
    {
        return ptr::null_mut();
    }
    s.target.as_raw()
}

/// # Safety
/// The UI must detach the back buffer before closing the adapter once.
#[no_mangle]
pub unsafe extern "C" fn ll_surface_close(surface: *mut Surface) {
    if !surface.is_null() {
        drop(Box::from_raw(surface))
    }
}
