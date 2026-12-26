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
    shared: Vec<(u32, IDirect3DSurface9)>,
    size: (u32,u32),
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
        shared: Vec::new(),
        size: (w,h),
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
/// The caller holds D3DImage.Lock and a live local decoder slot. D3D9 shared
/// handles are opaque 32-bit tokens, never addresses supplied by a peer.
#[no_mangle]
pub unsafe extern "C" fn ll_surface_shared(surface: *mut Surface, token: u32) -> *mut c_void {
    let Some(s) = surface.as_mut() else { return ptr::null_mut() };
    if token == 0 { return ptr::null_mut(); }
    if let Some((_, texture)) = s.shared.iter().find(|(id,_)| *id==token) {
        return texture.as_raw();
    }
    let mut handle=HANDLE(token as usize as *mut c_void);
    let mut texture=None;
    if s.device.CreateTexture(s.size.0,s.size.1,1,D3DUSAGE_RENDERTARGET as u32,
        D3DFMT_X8R8G8B8,D3DPOOL_DEFAULT,&mut texture,&mut handle).is_err() {
        return ptr::null_mut();
    }
    let Some(view)=texture.and_then(|t|t.GetSurfaceLevel(0).ok()) else { return ptr::null_mut() };
    let address=view.as_raw();
    if s.shared.len()>=4 {s.shared.remove(0);}
    s.shared.push((token,view));
    address
}

/// # Safety
/// The UI must detach the back buffer before closing the adapter once.
#[no_mangle]
pub unsafe extern "C" fn ll_surface_close(surface: *mut Surface) {
    if !surface.is_null() {
        drop(Box::from_raw(surface))
    }
}
